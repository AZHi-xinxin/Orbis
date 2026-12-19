package me.rerere.rikkahub.ui.pages.orbis

import android.content.Context
import android.graphics.Paint
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects
import kotlin.math.*
import kotlin.random.Random

internal data class OrbisEffectPlaybackRequest(
    val playId: Long,
    val effectId: String,
)

internal data class OrbisPatInteractionCallbacks(
    val onPatAvatar: (target: String, openNoteDialog: Boolean) -> Unit = { _, _ -> },
    val onReplayEffect: (effectId: String) -> Unit = {},
    val customKeywords: Map<String, String> = emptyMap(),
    val effectsEnabled: Boolean = false,
    val reducedMotion: Boolean = false,
)

internal val LocalOrbisPatInteraction = compositionLocalOf { OrbisPatInteractionCallbacks() }

internal fun isSystemReducedMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

/**
 * Per-conversation effect watermark store (14586 §2, 14588 §1).
 * - First open seeds watermark to latest existing message so historical messages never burst-play.
 * - Reopening after unseen pats/messages plays ONLY the single latest matched effect.
 */
internal object OrbisEffectWatermarkStore {
    private const val PREFS = "orbis_effect_watermarks_v1"

    fun get(context: Context, conversationId: String): Long? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(conversationId)) prefs.getLong(conversationId, 0L) else null
    }

    fun set(context: Context, conversationId: String, timestampMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(conversationId, timestampMs)
            .apply()
    }
}

/**
 * Fullscreen semi-transparent non-blocking effect overlay (14583, 14586 §5, 14587, 14588).
 * - Duration 1.6s–2.8s.
 * - Tap anywhere dismisses immediately WITHOUT consuming the touch event (does not block interaction).
 * - Automatically skipped when system reduced motion is enabled.
 */
@Composable
internal fun OrbisFullscreenEffectOverlay(
    request: OrbisEffectPlaybackRequest?,
    reducedMotion: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (request == null || reducedMotion) return
    val spec = remember(request.effectId) { OrbisPatEffects.findById(request.effectId) } ?: return
    val durationMs = spec.durationMs.coerceIn(1500, 3000)
    var progress by remember(request.playId) { mutableFloatStateOf(0f) }

    LaunchedEffect(request.playId) {
        val startNanos = withFrameNanos { it }
        while (true) {
            val nowNanos = withFrameNanos { it }
            val elapsedMs = (nowNanos - startNanos) / 1_000_000L
            if (elapsedMs >= durationMs) {
                onDismiss()
                break
            }
            progress = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        }
    }

    val particles = remember(request.playId, spec.id) {
        val rng = Random(request.playId xor spec.id.hashCode().toLong())
        List(42) {
            EffectParticle(
                x = rng.nextFloat(),
                y = rng.nextFloat(),
                vx = (rng.nextFloat() - 0.5f) * 2f,
                vy = rng.nextFloat(),
                size = 0.6f + rng.nextFloat() * 1.1f,
                phase = rng.nextFloat() * 6.283185f,
                colorIndex = rng.nextInt(6),
                delay = rng.nextFloat() * 0.35f,
            )
        }
    }

    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // Initial-pass peek dismisses immediately on any touch WITHOUT consuming pointer input!
            .pointerInput(request.playId) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed && !it.previousPressed }) {
                            onDismiss()
                            break
                        }
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (size.width <= 1f || size.height <= 1f) return@Canvas
            val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
            val fadeOut = if (t > 0.78f) ((1f - t) / 0.22f).coerceIn(0f, 1f) else 1f
            val fadeIn = (t / 0.12f).coerceIn(0f, 1f)
            val env = safeEffectAlpha(fadeIn * fadeOut)

            when (spec.id) {
                "sparkles" -> drawSparkles(t, env, particles)
                "hearts" -> drawFloatingEmojiColumn(t, env, particles, "❤️", textPaint, rise = true)
                "heartbeat" -> drawHeartbeat(t, env, textPaint)
                "bomb" -> drawBomb(t, env, particles, textPaint)
                "anger" -> drawAnger(t, env, textPaint)
                "fireworks" -> drawFireworks(t, env, particles)
                "confetti" -> drawConfetti(t, env, particles)
                "sakura" -> drawDriftingEmoji(t, env, particles, "🌸", textPaint, windX = 0.35f)
                "snow" -> drawSnow(t, env, particles)
                "rain" -> drawRain(t, env, particles)
                "lightning" -> drawLightning(t, env)
                "fire" -> drawFire(t, env, particles)
                "moon" -> drawMoonNight(t, env, particles, textPaint)
                "sleep" -> drawSleepZzz(t, env, particles, textPaint)
                "bubbles" -> drawBubbles(t, env, particles)
                "shooting_stars" -> drawShootingStars(t, env, particles)
                "paw_prints" -> drawPawPrints(t, env, textPaint)
                "wave" -> drawWavingHand(t, env, textPaint)
                "head_pat" -> drawHeadPat(t, env, textPaint)
                "leaves" -> drawDriftingEmoji(t, env, particles, "🍃", textPaint, windX = 0.65f)
                "star_rain" -> drawFloatingEmojiColumn(t, env, particles, "⭐", textPaint, rise = false)
                "morning_glow" -> drawMorningGlow(t, env, particles)
                "birthday" -> drawBirthday(t, env, particles, textPaint)
                "hug" -> drawHug(t, env, textPaint)
                else -> drawSparkles(t, env, particles)
            }
        }
    }
}

private data class EffectParticle(
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val size: Float,
    val phase: Float,
    val colorIndex: Int,
    val delay: Float,
)

internal fun safeEffectAlpha(value: Float, max: Float = 1f): Float =
    if (value.isFinite()) value.coerceIn(0f, max.coerceIn(0f, 1f)) else 0f

/**
 * Computes the hug effect envelope safely for any progress value.
 * In IEEE-754 float32, `PI.toFloat()` is slightly greater than π, so `sin(1f * PI.toFloat())`
 * evaluates to `-8.742278e-8f`. Without clamping to `[0f, 1f]` before `.pow(0.7f)`, the final
 * frame produces `Float.NaN`, crashing Compose `Color.copy(alpha = NaN)` / `NaN.roundToInt()`.
 */
internal fun hugCloseFactor(t: Float): Float {
    if (!t.isFinite()) return 0f
    val clamped = t.coerceIn(0f, 1f)
    return sin(clamped * PI.toFloat()).coerceIn(0f, 1f).pow(0.7f)
}

private fun DrawScope.drawEmoji(
    emoji: String,
    cx: Float,
    cy: Float,
    pxSize: Float,
    alpha: Float,
    paint: Paint,
    rotationDeg: Float = 0f,
) {
    if (!cx.isFinite() || !cy.isFinite() || !pxSize.isFinite() || !alpha.isFinite() || !rotationDeg.isFinite()) return
    val clampedAlpha = safeEffectAlpha(alpha)
    if (clampedAlpha <= 0.01f || pxSize <= 1f) return
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        paint.textSize = pxSize
        paint.alpha = (clampedAlpha * 255f).roundToInt()
        native.save()
        native.translate(cx, cy)
        if (rotationDeg != 0f) native.rotate(rotationDeg)
        native.drawText(emoji, 0f, pxSize * 0.35f, paint)
        native.restore()
    }
}

private fun DrawScope.drawSparkles(t: Float, env: Float, particles: List<EffectParticle>) {
    val cx = size.width * 0.5f
    val cy = size.height * 0.45f
    val maxR = hypot(size.width, size.height) * 0.52f
    val palette = listOf(Color(0xFFFFE57F), Color(0xFFFFD54F), Color(0xFFFFFFFF), Color(0xFFFFB74D), Color(0xFFB3E5FC), Color(0xFFF8BBD0))
    particles.forEachIndexed { idx, p ->
        val lt = ((t - p.delay * 0.5f) / 0.85f).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEachIndexed
        val ease = 1f - (1f - lt).pow(3)
        val angle = p.phase + idx * 0.15f
        val dist = maxR * (0.2f + 0.8f * p.vy) * ease
        val x = cx + cos(angle) * dist
        val y = cy + sin(angle) * dist
        val twinkle = (0.5f + 0.5f * sin(lt * 18f + p.phase))
        val a = env * (1f - lt * 0.65f) * twinkle
        val r = (7f + p.size * 11f) * (1f - lt * 0.3f)
        val color = palette[p.colorIndex % palette.size].copy(alpha = a.coerceIn(0f, 1f))
        // 4-point star
        val path = Path().apply {
            moveTo(x, y - r)
            quadraticTo(x, y, x + r, y)
            quadraticTo(x, y, x, y + r)
            quadraticTo(x, y, x - r, y)
            quadraticTo(x, y, x, y - r)
            close()
        }
        drawPath(path, color)
    }
}

private fun DrawScope.drawFloatingEmojiColumn(
    t: Float,
    env: Float,
    particles: List<EffectParticle>,
    emoji: String,
    paint: Paint,
    rise: Boolean,
) {
    particles.take(28).forEach { p ->
        val lt = ((t - p.delay) / (1f - p.delay).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * (0.08f + p.x * 0.84f) + sin(lt * 5f + p.phase) * 28f
        val y = if (rise) {
            size.height * (1.06f - lt * (1.15f + p.vy * 0.25f))
        } else {
            size.height * (-0.06f + lt * (1.18f + p.vy * 0.25f))
        }
        val a = env * sin(lt * PI.toFloat()).coerceIn(0f, 1f)
        val px = (36f + p.size * 34f)
        drawEmoji(emoji, x, y, px, a, paint, rotationDeg = sin(lt * 4f + p.phase) * 14f)
    }
}

private fun DrawScope.drawHeartbeat(t: Float, env: Float, paint: Paint) {
    val cx = size.width * 0.5f
    val cy = size.height * 0.46f
    // Two clear lub-dub pulses around t=0.28 and t=0.58
    val pulse1 = exp(-((t - 0.28f) / 0.08f).pow(2))
    val pulse2 = exp(-((t - 0.58f) / 0.08f).pow(2))
    val scale = 1f + 0.34f * (pulse1 + pulse2)
    val ringAlpha = (0.35f * (pulse1 + pulse2) * env).coerceIn(0f, 0.5f)
    if (ringAlpha > 0.01f) {
        drawCircle(
            color = Color(0xFFFF4081).copy(alpha = ringAlpha),
            radius = min(size.width, size.height) * (0.14f + 0.22f * (pulse1 + pulse2)),
            center = Offset(cx, cy),
            style = Stroke(width = 8f),
        )
    }
    drawEmoji("💗", cx, cy, min(size.width, size.height) * 0.28f * scale, env, paint)
}

private fun DrawScope.drawBomb(t: Float, env: Float, particles: List<EffectParticle>, paint: Paint) {
    val cx = size.width * 0.5f
    val cy = size.height * 0.48f
    if (t < 0.38f) {
        val dropT = (t / 0.38f).pow(2)
        val y = -60f + (cy + 60f) * dropT
        drawEmoji("💣", cx, y, 128f * (0.85f + 0.25f * dropT), 1f, paint, rotationDeg = -25f + dropT * 40f)
    } else {
        val bt = ((t - 0.38f) / 0.62f).coerceIn(0f, 1f)
        val shake = if (bt < 0.35f) sin(bt * 75f) * 18f * (1f - bt / 0.35f) else 0f
        val flash = (1f - bt * 3.5f).coerceIn(0f, 0.55f)
        if (flash > 0.01f) {
            drawRect(Color(0xFFFFAB40).copy(alpha = flash))
        }
        val radius = min(size.width, size.height) * 0.52f * (1f - (1f - bt).pow(3))
        drawCircle(
            brush = Brush.radialGradient(
                listOf(
                    Color(0xFFFFF176).copy(alpha = (0.7f * (1f - bt) * env).coerceIn(0f, 1f)),
                    Color(0xFFFF5722).copy(alpha = (0.45f * (1f - bt) * env).coerceIn(0f, 1f)),
                    Color.Transparent,
                ),
                center = Offset(cx + shake, cy),
                radius = radius.coerceAtLeast(10f),
            ),
            radius = radius,
            center = Offset(cx + shake, cy),
        )
        val colors = listOf(Color(0xFFFF7043), Color(0xFFFFCA28), Color(0xFF424242), Color(0xFFFFAB40))
        particles.forEach { p ->
            val d = radius * (0.45f + 0.75f * p.vy)
            val px = cx + shake + cos(p.phase) * d
            val py = cy + sin(p.phase) * d + bt * bt * 120f
            drawCircle(
                color = colors[p.colorIndex % colors.size].copy(alpha = ((1f - bt) * env).coerceIn(0f, 1f)),
                radius = (8f + p.size * 12f) * (1f - bt * 0.5f),
                center = Offset(px, py),
            )
        }
    }
}

private fun DrawScope.drawAnger(t: Float, env: Float, paint: Paint) {
    val edgeAlpha = safeEffectAlpha(0.42f * env * (0.65f + 0.35f * sin(t * 20f)), 0.5f)
    drawRect(
        brush = Brush.radialGradient(
            listOf(Color.Transparent, Color(0xFFD50000).copy(alpha = edgeAlpha)),
            center = Offset(size.width * 0.5f, size.height * 0.5f),
            radius = (max(size.width, size.height) * 0.72f).coerceAtLeast(1f),
        ),
    )
    val shakeX = sin(t * 58f) * 26f * env
    drawEmoji("💢", size.width * 0.5f + shakeX, size.height * 0.42f, 136f * (0.92f + 0.14f * sin(t * 24f)), env, paint)
}

private fun DrawScope.drawFireworks(t: Float, env: Float, particles: List<EffectParticle>) {
    drawRect(Color.Black.copy(alpha = (0.42f * env).coerceIn(0f, 0.45f)))
    val centers = listOf(
        Triple(0.28f, 0.30f, 0.02f),
        Triple(0.72f, 0.26f, 0.22f),
        Triple(0.50f, 0.44f, 0.40f),
    )
    val palette = listOf(Color(0xFFFF5252), Color(0xFFFFD740), Color(0xFF40C4FF), Color(0xFFE040FB), Color(0xFF69F0AE), Color(0xFFFFAB40))
    centers.forEachIndexed { bIdx, (rx, ry, startT) ->
        val lt = ((t - startT) / 0.58f).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEachIndexed
        val cx = size.width * rx
        val cy = size.height * ry
        val maxR = min(size.width, size.height) * 0.28f
        val ease = 1f - (1f - lt).coerceIn(0f, 1f).pow(2.6f)
        val burstAlpha = safeEffectAlpha((1f - lt * 0.85f) * env)
        val baseColor = palette[(bIdx * 2) % palette.size]
        for (k in 0 until 24) {
            val angle = k * (2f * PI.toFloat() / 24f) + bIdx * 0.3f
            val r = maxR * ease * (0.75f + 0.25f * (k % 3) / 2f)
            val tailR = (r - 22f).coerceAtLeast(0f)
            val gravity = lt * lt * 55f
            val sx = cx + cos(angle) * tailR
            val sy = cy + sin(angle) * tailR + gravity * 0.7f
            val ex = cx + cos(angle) * r
            val ey = cy + sin(angle) * r + gravity
            val c = if (k % 2 == 0) baseColor else palette[(bIdx * 2 + 1) % palette.size]
            drawLine(c.copy(alpha = burstAlpha), Offset(sx, sy), Offset(ex, ey), strokeWidth = 5f, cap = StrokeCap.Round)
            drawCircle(Color.White.copy(alpha = burstAlpha * 0.9f), radius = 3.5f, center = Offset(ex, ey))
        }
    }
}

private fun DrawScope.drawConfetti(t: Float, env: Float, particles: List<EffectParticle>) {
    val palette = listOf(Color(0xFFFF5252), Color(0xFFFFD740), Color(0xFF40C4FF), Color(0xFF69F0AE), Color(0xFFE040FB), Color(0xFFFFAB40))
    particles.forEach { p ->
        val lt = ((t - p.delay * 0.6f) / (1f - p.delay * 0.6f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * p.x + sin(lt * 8f + p.phase) * 42f
        val y = -30f + (size.height + 80f) * lt * (0.75f + 0.45f * p.vy)
        val w = 14f + p.size * 10f
        val h = (6f + p.size * 6f) * (0.35f + 0.65f * abs(cos(lt * 12f + p.phase)))
        drawRoundRect(
            color = palette[p.colorIndex % palette.size].copy(alpha = env),
            topLeft = Offset(x, y),
            size = Size(w, h),
            cornerRadius = CornerRadius(3f, 3f),
        )
    }
}

private fun DrawScope.drawDriftingEmoji(
    t: Float,
    env: Float,
    particles: List<EffectParticle>,
    emoji: String,
    paint: Paint,
    windX: Float,
) {
    particles.take(26).forEach { p ->
        val lt = ((t - p.delay * 0.7f) / (1f - p.delay * 0.7f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = (size.width * (p.x - 0.15f) + size.width * windX * lt + sin(lt * 6f + p.phase) * 32f)
        val y = -40f + (size.height + 90f) * lt * (0.8f + 0.35f * p.vy)
        val a = env * sin(lt * PI.toFloat()).coerceIn(0f, 1f)
        drawEmoji(emoji, x, y, 32f + p.size * 26f, a, paint, rotationDeg = (lt * 220f + p.phase * 40f))
    }
}

private fun DrawScope.drawSnow(t: Float, env: Float, particles: List<EffectParticle>) {
    particles.forEach { p ->
        val lt = ((t - p.delay * 0.7f) / (1f - p.delay * 0.7f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * p.x + sin(lt * 4.5f + p.phase) * 36f
        val y = -20f + (size.height + 60f) * lt * (0.65f + 0.45f * p.vy)
        val r = 5f + p.size * 7f
        drawCircle(Color.White.copy(alpha = (0.82f * env).coerceIn(0f, 1f)), radius = r, center = Offset(x, y))
        drawCircle(Color(0xFFB3E5FC).copy(alpha = (0.35f * env).coerceIn(0f, 1f)), radius = r * 1.6f, center = Offset(x, y))
    }
}

private fun DrawScope.drawRain(t: Float, env: Float, particles: List<EffectParticle>) {
    drawRect(Color(0xFF102030).copy(alpha = (0.20f * env).coerceIn(0f, 0.22f)))
    particles.forEach { p ->
        val dropY = ((p.y + t * (2.6f + p.vy)) % 1.15f) * size.height - 40f
        val dropX = p.x * size.width - (dropY * 0.12f)
        drawLine(
            color = Color(0xFFB3E5FC).copy(alpha = (0.65f * env).coerceIn(0f, 1f)),
            start = Offset(dropX, dropY),
            end = Offset(dropX - 8f, dropY + 42f + p.size * 18f),
            strokeWidth = 2.6f,
            cap = StrokeCap.Round,
        )
    }
    // Glass water streaks sliding down slowly
    particles.take(10).forEach { p ->
        val gx = size.width * (0.1f + p.x * 0.8f)
        val gy = size.height * (0.15f + p.y * 0.45f) + t * 90f * p.size
        drawOval(
            color = Color(0xFFE1F5FE).copy(alpha = (0.45f * env).coerceIn(0f, 1f)),
            topLeft = Offset(gx - 5f, gy - 8f),
            size = Size(10f, 16f),
        )
    }
}

private fun DrawScope.drawLightning(t: Float, env: Float) {
    val flash = (exp(-((t - 0.18f) / 0.09f).pow(2)) + 0.65f * exp(-((t - 0.45f) / 0.08f).pow(2)))
    drawRect(Color.White.copy(alpha = (0.68f * flash).coerceIn(0f, 0.75f)))
    val boltAlpha = (env * (0.4f + 0.6f * flash)).coerceIn(0f, 1f)
    val path = Path().apply {
        moveTo(size.width * 0.56f, 0f)
        lineTo(size.width * 0.44f, size.height * 0.30f)
        lineTo(size.width * 0.54f, size.height * 0.32f)
        lineTo(size.width * 0.38f, size.height * 0.66f)
        lineTo(size.width * 0.49f, size.height * 0.66f)
        lineTo(size.width * 0.41f, size.height * 0.92f)
    }
    drawPath(path, Color(0xFFFFF59D).copy(alpha = boltAlpha * 0.55f), style = Stroke(width = 20f, cap = StrokeCap.Round))
    drawPath(path, Color.White.copy(alpha = boltAlpha), style = Stroke(width = 7f, cap = StrokeCap.Round))
}

private fun DrawScope.drawFire(t: Float, env: Float, particles: List<EffectParticle>) {
    drawRect(
        brush = Brush.verticalGradient(
            listOf(Color.Transparent, Color(0xFFFF5722).copy(alpha = (0.28f * env).coerceIn(0f, 0.3f))),
            startY = size.height * 0.5f,
            endY = size.height,
        ),
    )
    particles.forEach { p ->
        val lt = ((t * 1.4f + p.delay) % 1f)
        val x = size.width * (0.08f + p.x * 0.84f) + sin(lt * 10f + p.phase) * 20f
        val y = size.height * (1.02f - lt * (0.42f + 0.32f * p.vy))
        val r = (18f + p.size * 26f) * (1f - lt * 0.72f)
        val c = if (lt < 0.35f) Color(0xFFFFEB3B) else if (lt < 0.7f) Color(0xFFFF9800) else Color(0xFFFF3D00)
        drawCircle(c.copy(alpha = ((1f - lt) * 0.78f * env).coerceIn(0f, 1f)), radius = r, center = Offset(x, y))
    }
}

private fun DrawScope.drawMoonNight(t: Float, env: Float, particles: List<EffectParticle>, paint: Paint) {
    drawRect(Color(0xFF0A1026).copy(alpha = (0.48f * env).coerceIn(0f, 0.5f)))
    drawEmoji("🌙", size.width * 0.80f, size.height * 0.18f, 122f, env, paint, rotationDeg = -10f + sin(t * 3f) * 4f)
    particles.take(18).forEach { p ->
        val x = size.width * (0.08f + p.x * 0.84f)
        val y = size.height * (0.08f + p.y * 0.48f)
        val twinkle = (0.35f + 0.65f * abs(sin(t * 7f + p.phase))) * env
        drawCircle(Color(0xFFFFF9C4).copy(alpha = twinkle), radius = 3f + p.size * 4f, center = Offset(x, y))
    }
}

private fun DrawScope.drawSleepZzz(t: Float, env: Float, particles: List<EffectParticle>, paint: Paint) {
    drawRect(Color(0xFF0D1428).copy(alpha = (0.46f * (t.coerceAtMost(0.45f) / 0.45f) * env).coerceIn(0f, 0.5f)))
    listOf(0.0f, 0.25f, 0.5f).forEachIndexed { idx, offset ->
        val lt = ((t - offset * 0.6f) / 0.75f).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEachIndexed
        val x = size.width * (0.46f + idx * 0.08f) + sin(lt * 5f + idx) * 24f
        val y = size.height * (0.62f - lt * 0.36f)
        val a = env * sin(lt * PI.toFloat()).coerceIn(0f, 1f)
        drawEmoji("💤", x, y, 56f + idx * 18f, a, paint)
    }
}

private fun DrawScope.drawBubbles(t: Float, env: Float, particles: List<EffectParticle>) {
    particles.take(22).forEach { p ->
        val lt = ((t - p.delay * 0.6f) / (1f - p.delay * 0.6f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * (0.1f + p.x * 0.8f) + sin(lt * 6f + p.phase) * 26f
        val y = size.height * (1.05f - lt * (0.85f + 0.25f * p.vy))
        val popThreshold = 0.72f + (p.colorIndex % 3) * 0.07f
        val r = 18f + p.size * 24f
        if (lt < popThreshold) {
            drawCircle(Color(0xFF80DEEA).copy(alpha = 0.22f * env), radius = r, center = Offset(x, y))
            drawCircle(Color.White.copy(alpha = 0.7f * env), radius = r, center = Offset(x, y), style = Stroke(width = 3f))
            drawCircle(Color.White.copy(alpha = 0.65f * env), radius = r * 0.22f, center = Offset(x - r * 0.3f, y - r * 0.3f))
        } else {
            val pt = ((lt - popThreshold) / (1f - popThreshold)).coerceIn(0f, 1f)
            val popA = (1f - pt) * env
            for (k in 0 until 6) {
                val ang = k * (2f * PI.toFloat() / 6f)
                val dist = r * (1f + pt * 0.8f)
                drawCircle(Color.White.copy(alpha = popA), radius = 3.5f, center = Offset(x + cos(ang) * dist, y + sin(ang) * dist))
            }
        }
    }
}

private fun DrawScope.drawShootingStars(t: Float, env: Float, particles: List<EffectParticle>) {
    particles.take(7).forEachIndexed { idx, p ->
        val startT = idx * 0.11f
        val lt = ((t - startT) / 0.45f).coerceIn(0f, 1f)
        if (lt <= 0f || lt >= 1f) return@forEachIndexed
        val sx = size.width * (0.95f - p.x * 0.35f) - size.width * 0.9f * lt
        val sy = size.height * (0.08f + p.y * 0.38f) + size.height * 0.42f * lt
        val tailLen = 170f
        val a = env * sin(lt * PI.toFloat()).coerceIn(0f, 1f)
        drawLine(
            brush = Brush.linearGradient(
                listOf(Color.White.copy(alpha = a), Color(0xFFFFE57F).copy(alpha = a * 0.6f), Color.Transparent),
                start = Offset(sx, sy),
                end = Offset(sx + tailLen, sy - tailLen * 0.47f),
            ),
            start = Offset(sx, sy),
            end = Offset(sx + tailLen, sy - tailLen * 0.47f),
            strokeWidth = 6f,
            cap = StrokeCap.Round,
        )
        drawCircle(Color.White.copy(alpha = a), radius = 7f, center = Offset(sx, sy))
    }
}

private fun DrawScope.drawPawPrints(t: Float, env: Float, paint: Paint) {
    val steps = 7
    for (i in 0 until steps) {
        val appearAt = i * 0.10f
        if (t < appearAt) continue
        val age = (t - appearAt) / 0.45f
        val a = env * (1f - (age - 0.35f).coerceAtLeast(0f) * 1.4f).coerceIn(0f, 1f)
        val frac = (i + 0.5f) / steps.toFloat()
        val x = size.width * (0.10f + frac * 0.80f)
        val y = size.height * 0.52f + if (i % 2 == 0) -34f else 34f
        drawEmoji("🐾", x, y, 68f, a, paint, rotationDeg = 75f)
    }
}

private fun DrawScope.drawWavingHand(t: Float, env: Float, paint: Paint) {
    val slide = if (t < 0.22f) t / 0.22f else if (t > 0.78f) (1f - t) / 0.22f else 1f
    val x = size.width * (1.08f - 0.24f * slide)
    val y = size.height * 0.55f
    val waveDeg = sin(t * 26f) * 24f
    drawEmoji("👋", x, y, 132f, env, paint, rotationDeg = waveDeg)
}

private fun DrawScope.drawHeadPat(t: Float, env: Float, paint: Paint) {
    val cx = size.width * 0.5f
    val targetY = size.height * 0.44f
    // Descend from top, tap gently twice at t=0.40 and t=0.66
    val descent = (t / 0.30f).coerceIn(0f, 1f)
    val patBounce = sin(((t - 0.30f).coerceAtLeast(0f) / 0.50f) * 2f * PI.toFloat()).coerceAtLeast(0f) * 26f
    val y = -70f + (targetY + 70f) * (1f - (1f - descent).pow(2)) + patBounce
    val ripple = exp(-((t - 0.44f) / 0.12f).pow(2)) + exp(-((t - 0.68f) / 0.12f).pow(2))
    if (ripple > 0.05f) {
        drawCircle(
            color = Color(0xFFFFD180).copy(alpha = (0.35f * ripple * env).coerceIn(0f, 0.4f)),
            radius = 60f + ripple * 70f,
            center = Offset(cx, targetY + 46f),
            style = Stroke(width = 5f),
        )
    }
    drawEmoji("🤚", cx, y, 134f, env, paint, rotationDeg = -18f + patBounce * 0.4f)
}

private fun DrawScope.drawMorningGlow(t: Float, env: Float, particles: List<EffectParticle>) {
    val sweep = (t / 0.65f).coerceIn(0f, 1f)
    drawRect(
        brush = Brush.radialGradient(
            listOf(
                Color(0xFFFFF59D).copy(alpha = (0.55f * env).coerceIn(0f, 0.6f)),
                Color(0xFFFFCC80).copy(alpha = (0.35f * env).coerceIn(0f, 0.4f)),
                Color.Transparent,
            ),
            center = Offset(size.width * 0.12f, size.height * 0.22f),
            radius = (max(size.width, size.height) * (0.25f + 0.95f * sweep)).coerceAtLeast(1f),
        ),
    )
    particles.take(18).forEach { p ->
        val x = size.width * (0.05f + p.x * 0.85f * sweep)
        val y = size.height * (0.10f + p.y * 0.70f)
        drawCircle(Color(0xFFFFF9C4).copy(alpha = 0.55f * env), radius = 4f + p.size * 6f, center = Offset(x, y))
    }
}

private fun DrawScope.drawBirthday(t: Float, env: Float, particles: List<EffectParticle>, paint: Paint) {
    drawConfetti(t, env, particles)
    val pop = (1f - (1f - (t / 0.30f).coerceIn(0f, 1f)).pow(3))
    val bounce = 1f + 0.08f * sin(t * 14f)
    drawEmoji("🎂", size.width * 0.5f, size.height * 0.50f, 138f * pop * bounce, env, paint)
}

private fun DrawScope.drawHug(t: Float, env: Float, paint: Paint) {
    val close = hugCloseFactor(t)
    val warmAlpha = safeEffectAlpha(0.28f * close * env, 0.32f)
    drawRect(
        brush = Brush.radialGradient(
            listOf(Color(0xFFFFCCBC).copy(alpha = warmAlpha), Color.Transparent),
            center = Offset(size.width * 0.5f, size.height * 0.5f),
            radius = (max(size.width, size.height) * 0.58f).coerceAtLeast(1f),
        ),
    )
    val leftX = size.width * (0.02f + 0.34f * close)
    val rightX = size.width * (0.98f - 0.34f * close)
    val y = size.height * 0.48f
    drawEmoji("🤗", size.width * 0.5f, y, 120f * (0.7f + 0.35f * close), safeEffectAlpha(close * env), paint)
    val armAlpha = safeEffectAlpha(0.65f * close * env, 0.7f)
    drawArc(
        color = Color(0xFFFFAB91).copy(alpha = armAlpha),
        startAngle = -60f,
        sweepAngle = 120f,
        useCenter = false,
        topLeft = Offset(leftX - 80f, y - 90f),
        size = Size(160f, 180f),
        style = Stroke(width = 12f, cap = StrokeCap.Round),
    )
    drawArc(
        color = Color(0xFFFFAB91).copy(alpha = armAlpha),
        startAngle = 120f,
        sweepAngle = 120f,
        useCenter = false,
        topLeft = Offset(rightX - 80f, y - 90f),
        size = Size(160f, 180f),
        style = Stroke(width = 12f, cap = StrokeCap.Round),
    )
}

@Composable
internal fun OrbisPatNoteDialog(
    targetLabel: String,
    humanSuffix: String = "",
    onSaveHumanSuffix: ((String) -> Unit)? = null,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var note by remember { mutableStateOf("") }
    var editingSuffix by remember { mutableStateOf(false) }
    var suffixDraft by remember(humanSuffix) { mutableStateOf(humanSuffix) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("拍一拍$targetLabel") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "附言可选（最多 30 字），留空则直接拍一下。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.replace("\n", "").replace("\r", "").take(30) },
                    singleLine = true,
                    placeholder = { Text("写一句附言（可留空）…") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (onSaveHumanSuffix != null) {
                    if (!editingSuffix) {
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "我的被拍后缀：${humanSuffix.ifBlank { "未设置" }}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { editingSuffix = true }) {
                                Text("修改")
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "设置别人或自己拍你时拼接在名字后的后缀（如「的头」「的肩膀」，留空即取消）：",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = suffixDraft,
                                onValueChange = { suffixDraft = it.replace("\n", "").replace("\r", "").take(16) },
                                singleLine = true,
                                placeholder = { Text("例如：的头 / 的小脑袋") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            androidx.compose.foundation.layout.Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
                            ) {
                                TextButton(onClick = {
                                    suffixDraft = humanSuffix
                                    editingSuffix = false
                                }) { Text("收起") }
                                TextButton(onClick = {
                                    onSaveHumanSuffix(suffixDraft.trim())
                                    editingSuffix = false
                                }) { Text("保存后缀") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(note.trim().ifEmpty { null }) }) { Text("拍一下") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
