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
                "firecracker" -> drawFirecracker(t, env, particles)
                "double_bang" -> drawDoubleBang(t, env, particles)
                "sky_rocket" -> drawSkyRocket(t, env, particles)
                "red_packet" -> drawRedPacketRain(t, env, particles, textPaint)
                "lantern_fest" -> drawLanternFest(t, env, particles)
                "sparkler" -> drawSparkler(t, env, particles)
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

internal data class DoubleBangPhase(
    val groundFlash: Float,
    val launchProgress: Float,
    val airBurstProgress: Float,
    val shakeX: Float,
)

/**
 * Pure NaN-safe timeline for the two-stage Chinese "二踢脚" (double-bang) firecracker:
 * 0.00..0.22 fuse sizzle on ground -> 0.22..0.38 first ground bang -> 0.26..0.56 rapid ascent ->
 * 0.56..1.00 high-altitude second bang & crimson-gold chrysanthemum burst.
 */
internal fun doubleBangTimeline(rawT: Float): DoubleBangPhase {
    if (!rawT.isFinite()) return DoubleBangPhase(0f, 0f, 0f, 0f)
    val t = rawT.coerceIn(0f, 1f)
    val groundFlash = if (t in 0.22f..0.40f) {
        val u = ((t - 0.22f) / 0.18f).coerceIn(0f, 1f)
        (1f - u).pow(2)
    } else 0f
    val launchProgress = if (t <= 0.26f) 0f
    else if (t >= 0.56f) 1f
    else {
        val u = ((t - 0.26f) / 0.30f).coerceIn(0f, 1f)
        1f - (1f - u).pow(2)
    }
    val airBurstProgress = if (t < 0.56f) 0f else ((t - 0.56f) / 0.44f).coerceIn(0f, 1f)
    val groundShake = if (t in 0.22f..0.36f) {
        val u = ((t - 0.22f) / 0.14f).coerceIn(0f, 1f)
        sin(u * 44f) * 14f * (1f - u)
    } else 0f
    val airShake = if (t in 0.56f..0.74f) {
        val u = ((t - 0.56f) / 0.18f).coerceIn(0f, 1f)
        sin(u * 62f) * 20f * (1f - u)
    } else 0f
    return DoubleBangPhase(
        groundFlash = safeEffectAlpha(groundFlash),
        launchProgress = launchProgress.coerceIn(0f, 1f),
        airBurstProgress = airBurstProgress.coerceIn(0f, 1f),
        shakeX = groundShake + airShake,
    )
}

internal data class NormalizedPoint(val x: Float, val y: Float)

/**
 * Pure NaN-safe S-curve flight path for a mischievous "窜天猴" (whistling sky rocket)
 * across normalized screen coordinates `[0..1, 0..1]`.
 */
internal fun skyRocketTrajectory(rawU: Float, lane: Int): NormalizedPoint {
    val u = if (rawU.isFinite()) rawU.coerceIn(0f, 1f) else 0f
    val startX = when (lane % 3) {
        0 -> 0.20f
        1 -> 0.78f
        else -> 0.48f
    }
    val endX = when (lane % 3) {
        0 -> 0.68f
        1 -> 0.26f
        else -> 0.56f
    }
    val endY = when (lane % 3) {
        0 -> 0.22f
        1 -> 0.28f
        else -> 0.18f
    }
    val swaySign = if (lane % 2 == 0) 1f else -1f
    val ease = 1f - (1f - u).pow(1.6f)
    val wobble = sin(u * 3.2f * PI.toFloat()) * 0.10f * (1f - u * 0.35f) * swaySign
    val x = (startX + (endX - startX) * ease + wobble).coerceIn(0.05f, 0.95f)
    val y = (0.96f - (0.96f - endY) * ease).coerceIn(0.08f, 0.98f)
    return NormalizedPoint(x, y)
}

/**
 * Pure NaN-safe figure-eight ribbon flourish for the handheld "仙女棒" (sparkler) tip.
 */
internal fun sparklerTracePoint(rawT: Float): NormalizedPoint {
    val t = if (rawT.isFinite()) rawT.coerceIn(0f, 1f) else 0f
    val theta = t * 2f * PI.toFloat()
    val x = (0.50f + 0.30f * sin(theta)).coerceIn(0.10f, 0.90f)
    val y = (0.44f + 0.14f * sin(2f * theta) - 0.04f * cos(theta)).coerceIn(0.16f, 0.76f)
    return NormalizedPoint(x, y)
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
    drawRect(Color(0xFF0A0918).copy(alpha = safeEffectAlpha(0.44f * env, 0.46f)))
    val bursts = listOf(
        Triple(0.24f, 0.28f, 0.00f),
        Triple(0.74f, 0.24f, 0.14f),
        Triple(0.50f, 0.38f, 0.26f),
        Triple(0.32f, 0.48f, 0.38f),
        Triple(0.70f, 0.44f, 0.48f),
    )
    val palette = listOf(
        Color(0xFFFF5252),
        Color(0xFFFFD740),
        Color(0xFF40C4FF),
        Color(0xFFE040FB),
        Color(0xFF69F0AE),
        Color(0xFFFFAB40),
    )
    bursts.forEachIndexed { bIdx, (rx, ry, startT) ->
        val local = ((t - startT) / 0.56f).coerceIn(0f, 1f)
        if (local <= 0f) return@forEachIndexed
        val cx = size.width * rx
        val cy = size.height * ry
        // Brief ascending golden launch streak before each burst blooms
        if (local < 0.22f) {
            val rise = (local / 0.22f).coerceIn(0f, 1f)
            val easeRise = 1f - (1f - rise).pow(2)
            val startY = size.height * 0.94f
            val curY = startY + (cy - startY) * easeRise
            val tailY = (curY + 76f).coerceAtMost(startY + 24f).coerceAtLeast(curY + 4f)
            val trailAlpha = safeEffectAlpha((1f - rise * 0.25f) * env)
            drawLine(
                brush = Brush.verticalGradient(
                    listOf(Color(0xFFFFF59D).copy(alpha = trailAlpha), Color(0xFFFF9100).copy(alpha = trailAlpha * 0.55f), Color.Transparent),
                    startY = curY,
                    endY = tailY,
                ),
                start = Offset(cx, curY),
                end = Offset(cx, tailY),
                strokeWidth = 5f,
                cap = StrokeCap.Round,
            )
            drawCircle(Color.White.copy(alpha = trailAlpha), radius = 4.5f, center = Offset(cx, curY))
            return@forEachIndexed
        }
        val lt = ((local - 0.22f) / 0.78f).coerceIn(0f, 1f)
        val maxR = min(size.width, size.height) * (0.24f + if (bIdx == 2) 0.08f else 0.02f)
        val ease = 1f - (1f - lt).coerceIn(0f, 1f).pow(2.5f)
        val burstAlpha = safeEffectAlpha((1f - lt * 0.85f) * env)
        val primary = palette[(bIdx * 2) % palette.size]
        val secondary = palette[(bIdx * 2 + 1) % palette.size]
        if (lt < 0.25f) {
            val flashA = safeEffectAlpha((1f - lt / 0.25f) * 0.42f * env)
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(Color(0xFFFFF9C4).copy(alpha = flashA), primary.copy(alpha = flashA * 0.4f), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = (maxR * 0.65f).coerceAtLeast(10f),
                ),
                radius = maxR * 0.65f,
                center = Offset(cx, cy),
            )
        }
        for (k in 0 until 24) {
            val angle = k * (2f * PI.toFloat() / 24f) + bIdx * 0.28f
            val r = maxR * ease * (0.76f + 0.24f * (k % 3) / 2f)
            val tailR = (r - 26f).coerceAtLeast(0f)
            val gravity = lt * lt * 60f
            val sx = cx + cos(angle) * tailR
            val sy = cy + sin(angle) * tailR + gravity * 0.7f
            val ex = cx + cos(angle) * r
            val ey = cy + sin(angle) * r + gravity
            val c = if (k % 2 == 0) primary else secondary
            drawLine(c.copy(alpha = burstAlpha), Offset(sx, sy), Offset(ex, ey), strokeWidth = 5f, cap = StrokeCap.Round)
            val twinkle = 0.65f + 0.35f * sin(lt * 22f + k)
            drawCircle(Color.White.copy(alpha = safeEffectAlpha(burstAlpha * twinkle)), radius = 3.5f, center = Offset(ex, ey))
        }
        // Inner chrysanthemum ring
        val innerAlpha = safeEffectAlpha((1f - lt * 0.92f) * env)
        for (j in 0 until 12) {
            val angle = j * (2f * PI.toFloat() / 12f) + bIdx * 0.45f
            val r = maxR * 0.48f * ease
            val ex = cx + cos(angle) * r
            val ey = cy + sin(angle) * r + lt * lt * 32f
            drawCircle(Color(0xFFFFF59D).copy(alpha = innerAlpha), radius = 3.8f, center = Offset(ex, ey))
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

private fun DrawScope.drawFirecracker(t: Float, env: Float, particles: List<EffectParticle>) {
    val count = 14
    val topY = size.height * 0.11f
    val bottomY = size.height * 0.80f
    val stepY = (bottomY - topY) / (count - 1).coerceAtLeast(1)
    val burnFrac = ((t - 0.04f) / 0.80f).coerceIn(0f, 1f)
    val microShake = if (t in 0.06f..0.86f) sin(t * 95f) * 7f * env else 0f
    val cx = size.width * 0.50f + microShake

    // Subtle warm festive glow behind the string
    drawRect(
        brush = Brush.radialGradient(
            listOf(Color(0xFFFF5252).copy(alpha = safeEffectAlpha(0.16f * env)), Color.Transparent),
            center = Offset(cx, size.height * 0.46f),
            radius = (max(size.width, size.height) * 0.62f).coerceAtLeast(1f),
        ),
    )

    // Remaining golden hanging cord & festive top knot
    val activeIdxFromBottom = (burnFrac * count).toInt().coerceIn(0, count)
    val lowestUnexploded = (count - 1 - activeIdxFromBottom).coerceAtLeast(0)
    val cordEndY = topY + lowestUnexploded * stepY
    if (burnFrac < 0.96f) {
        drawLine(
            color = Color(0xFFFFD54F).copy(alpha = safeEffectAlpha(0.92f * env)),
            start = Offset(cx, topY - 40f),
            end = Offset(cx, cordEndY),
            strokeWidth = 5f,
            cap = StrokeCap.Round,
        )
        // Red & gold festive header medallion
        drawCircle(Color(0xFFD50000).copy(alpha = env), radius = 16f, center = Offset(cx, topY - 36f))
        drawCircle(Color(0xFFFFD740).copy(alpha = env), radius = 16f, center = Offset(cx, topY - 36f), style = Stroke(width = 3.5f))
    }

    // Draw each firecracker from top (0) to bottom (count - 1); detonates bottom -> top
    for (i in 0 until count) {
        val orderFromBottom = count - 1 - i
        val blastT = 0.05f + (orderFromBottom.toFloat() / count.toFloat()) * 0.76f
        val sway = sin(t * 14f + i * 0.8f) * 6f
        val side = if (i % 2 == 0) -1f else 1f
        val x = cx + side * 26f + sway
        val y = topY + i * stepY

        if (t < blastT) {
            // Unexploded red cylinder with golden caps
            val w = 38f
            val h = 15f
            drawRoundRect(
                color = Color(0xFFE53935).copy(alpha = env),
                topLeft = Offset(x - w * 0.5f, y - h * 0.5f),
                size = Size(w, h),
                cornerRadius = CornerRadius(4f, 4f),
            )
            drawRect(
                color = Color(0xFFFFD740).copy(alpha = env),
                topLeft = Offset(x - w * 0.5f, y - h * 0.5f),
                size = Size(6f, h),
            )
            drawRect(
                color = Color(0xFFFFD740).copy(alpha = env),
                topLeft = Offset(x + w * 0.5f - 6f, y - h * 0.5f),
                size = Size(6f, h),
            )
        } else {
            // Detonated flash, shockwave ring & smoke puff
            val age = ((t - blastT) / 0.24f).coerceIn(0f, 1f)
            if (age < 1f) {
                val popA = safeEffectAlpha((1f - age) * env)
                val ringR = 14f + age * 78f
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(
                            Color.White.copy(alpha = safeEffectAlpha(popA * 0.95f)),
                            Color(0xFFFFAB40).copy(alpha = safeEffectAlpha(popA * 0.70f)),
                            Color.Transparent,
                        ),
                        center = Offset(x, y),
                        radius = ringR.coerceAtLeast(4f),
                    ),
                    radius = ringR,
                    center = Offset(x, y),
                )
                drawCircle(
                    color = Color(0xFFFFE57F).copy(alpha = safeEffectAlpha(popA * 0.65f)),
                    radius = ringR * 0.85f,
                    center = Offset(x, y),
                    style = Stroke(width = 4f),
                )
                for (s in 0 until 8) {
                    val ang = s * (2f * PI.toFloat() / 8f) + i * 0.7f
                    val d = 12f + age * 88f
                    drawLine(
                        color = Color(0xFFFFEB3B).copy(alpha = popA),
                        start = Offset(x + cos(ang) * d * 0.55f, y + sin(ang) * d * 0.55f),
                        end = Offset(x + cos(ang) * d, y + sin(ang) * d),
                        strokeWidth = 3.5f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            // Wispy rising smoke
            val smokeAge = ((t - blastT) / 0.52f).coerceIn(0f, 1f)
            if (smokeAge < 1f) {
                val smokeA = safeEffectAlpha((1f - smokeAge) * 0.18f * env, 0.20f)
                drawCircle(
                    color = Color(0xFFECEFF1).copy(alpha = smokeA),
                    radius = 18f + smokeAge * 36f,
                    center = Offset(x + side * smokeAge * 18f, y - smokeAge * 44f),
                )
            }
        }
    }

    // Flying red firecracker paper scraps fluttering across the screen
    val scrapPalette = listOf(Color(0xFFE53935), Color(0xFFD50000), Color(0xFFFF5252), Color(0xFFFFD740))
    particles.forEachIndexed { idx, p ->
        val originIdx = idx % count
        val orderFromBottom = count - 1 - originIdx
        val blastT = 0.05f + (orderFromBottom.toFloat() / count.toFloat()) * 0.76f
        if (t <= blastT) return@forEachIndexed
        val dt = ((t - blastT) / (1f - blastT).coerceAtLeast(0.18f)).coerceIn(0f, 1f)
        val originY = topY + originIdx * stepY
        val px = cx + p.vx * size.width * 0.42f * dt + sin(dt * 10f + p.phase) * 20f
        val py = originY - 40f * sin(dt * PI.toFloat()).coerceIn(0f, 1f) + dt * dt * size.height * 0.38f
        val scrapA = safeEffectAlpha((1f - dt * 0.75f) * env)
        val w = 12f + p.size * 8f
        val h = (6f + p.size * 5f) * (0.35f + 0.65f * abs(cos(dt * 16f + p.phase)))
        drawRoundRect(
            color = scrapPalette[p.colorIndex % scrapPalette.size].copy(alpha = scrapA),
            topLeft = Offset(px, py),
            size = Size(w, h),
            cornerRadius = CornerRadius(2f, 2f),
        )
    }
}

private fun DrawScope.drawDoubleBang(t: Float, env: Float, particles: List<EffectParticle>) {
    val phase = doubleBangTimeline(t)
    val cx = size.width * 0.50f + phase.shakeX
    val groundY = size.height * 0.84f
    val apexY = size.height * 0.24f

    // Subtle twilight veil that intensifies for the high-altitude burst
    val nightAlpha = safeEffectAlpha((0.18f + 0.28f * phase.airBurstProgress) * env, 0.46f)
    drawRect(Color(0xFF140814).copy(alpha = nightAlpha))

    // Stage 1: Upright double-chamber firecracker sputtering fuse sparks on the ground
    if (t < 0.27f) {
        val bodyW = 36f
        val bodyH = 74f
        drawRoundRect(
            color = Color(0xFFD50000).copy(alpha = env),
            topLeft = Offset(cx - bodyW * 0.5f, groundY - bodyH),
            size = Size(bodyW, bodyH),
            cornerRadius = CornerRadius(8f, 8f),
        )
        // Golden twin waist bands (double-chamber hallmark)
        drawRect(Color(0xFFFFD740).copy(alpha = env), Offset(cx - bodyW * 0.5f, groundY - bodyH * 0.54f), Size(bodyW, 8f))
        drawRect(Color(0xFFFFD740).copy(alpha = env), Offset(cx - bodyW * 0.5f, groundY - 10f), Size(bodyW, 8f))
        drawRect(Color(0xFFFFD740).copy(alpha = env), Offset(cx - bodyW * 0.5f, groundY - bodyH + 2f), Size(bodyW, 8f))
        // Sputtering fuse spark at side-bottom
        val sparkX = cx + bodyW * 0.5f + 10f
        val sparkY = groundY - 18f
        val flicker = 0.6f + 0.4f * sin(t * 120f)
        drawCircle(Color(0xFFFFF59D).copy(alpha = safeEffectAlpha(flicker * env)), radius = 9f, center = Offset(sparkX, sparkY))
        for (k in 0 until 6) {
            val ang = k * 1.05f + t * 24f
            drawLine(
                color = Color(0xFFFFAB40).copy(alpha = safeEffectAlpha(0.9f * env)),
                start = Offset(sparkX, sparkY),
                end = Offset(sparkX + cos(ang) * 18f, sparkY + sin(ang) * 18f),
                strokeWidth = 3f,
                cap = StrokeCap.Round,
            )
        }
    }

    // Stage 2: First bang on ground ("咚!") — flash, ground shockwave & smoke ring
    if (phase.groundFlash > 0.01f) {
        val flashR = min(size.width, size.height) * (0.12f + 0.28f * (1f - phase.groundFlash))
        drawRect(Color(0xFFFFAB40).copy(alpha = safeEffectAlpha(phase.groundFlash * 0.28f * env, 0.30f)))
        drawCircle(
            brush = Brush.radialGradient(
                listOf(
                    Color.White.copy(alpha = safeEffectAlpha(phase.groundFlash * env)),
                    Color(0xFFFF6D00).copy(alpha = safeEffectAlpha(phase.groundFlash * 0.72f * env)),
                    Color.Transparent,
                ),
                center = Offset(cx, groundY),
                radius = flashR.coerceAtLeast(8f),
            ),
            radius = flashR,
            center = Offset(cx, groundY),
        )
        drawOval(
            color = Color(0xFFFFE082).copy(alpha = safeEffectAlpha(phase.groundFlash * 0.75f * env)),
            topLeft = Offset(cx - flashR, groundY - flashR * 0.28f),
            size = Size(flashR * 2f, flashR * 0.56f),
            style = Stroke(width = 6f),
        )
    }

    // Stage 3: Rapid rocket-like ascent with fiery golden plume
    if (t in 0.26f..0.57f && phase.launchProgress > 0.01f) {
        val curY = groundY + (apexY - groundY) * phase.launchProgress
        val tailY = (curY + 150f).coerceAtMost(groundY + 16f).coerceAtLeast(curY + 8f)
        drawLine(
            brush = Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = env),
                    Color(0xFFFFD740).copy(alpha = safeEffectAlpha(0.9f * env)),
                    Color(0xFFFF5722).copy(alpha = safeEffectAlpha(0.55f * env)),
                    Color.Transparent,
                ),
                startY = curY,
                endY = tailY,
            ),
            start = Offset(cx, curY),
            end = Offset(cx, tailY),
            strokeWidth = 10f,
            cap = StrokeCap.Round,
        )
        drawRoundRect(
            color = Color(0xFFE53935).copy(alpha = env),
            topLeft = Offset(cx - 12f, curY - 24f),
            size = Size(24f, 34f),
            cornerRadius = CornerRadius(6f, 6f),
        )
        drawCircle(Color.White.copy(alpha = env), radius = 8f, center = Offset(cx, curY + 12f))
    }

    // Stage 4: High-altitude second bang ("砰!!") — big crimson-gold chrysanthemum explosion
    val bt = phase.airBurstProgress
    if (bt > 0f) {
        if (bt < 0.22f) {
            val flashA = safeEffectAlpha((1f - bt / 0.22f) * 0.45f * env, 0.48f)
            drawRect(Color(0xFFFFD54F).copy(alpha = flashA))
        }
        val maxR = min(size.width, size.height) * 0.40f
        val ease = 1f - (1f - bt).coerceIn(0f, 1f).pow(2.5f)
        val shockR = maxR * 0.85f * ease
        val shockA = safeEffectAlpha((1f - bt * 1.4f) * 0.72f * env)
        if (shockA > 0.01f) {
            drawCircle(
                color = Color(0xFFFFE57F).copy(alpha = shockA),
                radius = shockR,
                center = Offset(cx, apexY),
                style = Stroke(width = 7f),
            )
        }
        val burstAlpha = safeEffectAlpha((1f - bt * 0.80f) * env)
        val burstColors = listOf(Color(0xFFFF1744), Color(0xFFFFD740), Color(0xFFFF6D00), Color(0xFFFFF59D))
        for (k in 0 until 30) {
            val ang = k * (2f * PI.toFloat() / 30f)
            val r = maxR * ease * (0.72f + 0.28f * (k % 3) / 2f)
            val tailR = (r - 36f).coerceAtLeast(0f)
            val grav = bt * bt * 85f
            val sx = cx + cos(ang) * tailR
            val sy = apexY + sin(ang) * tailR + grav * 0.7f
            val ex = cx + cos(ang) * r
            val ey = apexY + sin(ang) * r + grav
            drawLine(
                color = burstColors[k % burstColors.size].copy(alpha = burstAlpha),
                start = Offset(sx, sy),
                end = Offset(ex, ey),
                strokeWidth = 6f,
                cap = StrokeCap.Round,
            )
            drawCircle(Color.White.copy(alpha = safeEffectAlpha(burstAlpha * 0.92f)), radius = 4f, center = Offset(ex, ey))
        }
        // Inner golden crackle stars & falling red scraps
        particles.take(24).forEachIndexed { idx, p ->
            val d = maxR * (0.28f + 0.65f * p.vy) * ease
            val px = cx + cos(p.phase) * d
            val py = apexY + sin(p.phase) * d + bt * bt * 130f
            val a = safeEffectAlpha((1f - bt * 0.75f) * env)
            if (idx % 2 == 0) {
                drawCircle(Color(0xFFFFEA00).copy(alpha = a), radius = 4f + p.size * 3f, center = Offset(px, py))
            } else {
                drawRoundRect(
                    color = Color(0xFFE53935).copy(alpha = a),
                    topLeft = Offset(px, py),
                    size = Size(11f, 6f),
                    cornerRadius = CornerRadius(2f, 2f),
                )
            }
        }
    }
}

private fun DrawScope.drawSkyRocket(t: Float, env: Float, particles: List<EffectParticle>) {
    drawRect(Color(0xFF0E0D1D).copy(alpha = safeEffectAlpha(0.26f * env, 0.28f)))
    val launches = listOf(0.00f, 0.17f, 0.33f)
    val popPalettes = listOf(
        Color(0xFFFF5252) to Color(0xFFFFD740),
        Color(0xFF40C4FF) to Color(0xFFFFAB40),
        Color(0xFFFF4081) to Color(0xFF69F0AE),
    )

    launches.forEachIndexed { lane, startT ->
        val local = ((t - startT) / 0.64f).coerceIn(0f, 1f)
        if (local <= 0f) return@forEachIndexed
        val flightEnd = 0.56f
        val (primary, secondary) = popPalettes[lane % popPalettes.size]

        if (local <= flightEnd) {
            val u = (local / flightEnd).coerceIn(0f, 1f)
            // Curvy whistling spark wake (14 segments)
            val samples = 14
            for (s in 0 until samples) {
                val frac0 = (u - (s + 1) * 0.022f).coerceAtLeast(0f)
                val frac1 = (u - s * 0.022f).coerceAtLeast(0f)
                if (frac1 <= frac0) continue
                val p0 = skyRocketTrajectory(frac0, lane)
                val p1 = skyRocketTrajectory(frac1, lane)
                val segA = safeEffectAlpha((1f - s.toFloat() / samples) * 0.90f * env)
                drawLine(
                    color = if (s < 4) Color(0xFFFFF59D).copy(alpha = segA) else Color(0xFFFF9100).copy(alpha = segA),
                    start = Offset(p0.x * size.width, p0.y * size.height),
                    end = Offset(p1.x * size.width, p1.y * size.height),
                    strokeWidth = (8f - s * 0.45f).coerceAtLeast(2f),
                    cap = StrokeCap.Round,
                )
            }
            val head = skyRocketTrajectory(u, lane)
            val prev = skyRocketTrajectory((u - 0.03f).coerceAtLeast(0f), lane)
            val hx = head.x * size.width
            val hy = head.y * size.height
            val dx = hx - prev.x * size.width
            val dy = hy - prev.y * size.height
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val ux = dx / len
            val uy = dy / len
            // Thin bamboo tail stick trailing behind the red-gold rocket body
            drawLine(
                color = Color(0xFFFFE0B2).copy(alpha = safeEffectAlpha(0.85f * env)),
                start = Offset(hx - ux * 16f, hy - uy * 16f),
                end = Offset(hx - ux * 58f, hy - uy * 58f),
                strokeWidth = 3f,
                cap = StrokeCap.Round,
            )
            // Red rocket body + golden tip
            drawLine(
                color = Color(0xFFE53935).copy(alpha = env),
                start = Offset(hx - ux * 18f, hy - uy * 18f),
                end = Offset(hx + ux * 10f, hy + uy * 10f),
                strokeWidth = 12f,
                cap = StrokeCap.Round,
            )
            drawCircle(Color(0xFFFFD740).copy(alpha = env), radius = 6.5f, center = Offset(hx + ux * 10f, hy + uy * 10f))
            // Scattered fizz sparks around nozzle
            for (sp in 0 until 5) {
                val ang = sp * 1.25f + u * 25f
                val dist = 10f + (sp % 3) * 8f
                drawCircle(
                    color = Color(0xFFFFF59D).copy(alpha = safeEffectAlpha(0.85f * env)),
                    radius = 3f,
                    center = Offset(hx - ux * 18f + cos(ang) * dist, hy - uy * 18f + sin(ang) * dist),
                )
            }
        } else {
            // Playful high-altitude star pop ("啪!")
            val bt = ((local - flightEnd) / (1f - flightEnd)).coerceIn(0f, 1f)
            val apex = skyRocketTrajectory(1f, lane)
            val cx = apex.x * size.width
            val cy = apex.y * size.height
            val maxR = min(size.width, size.height) * 0.21f
            val ease = 1f - (1f - bt).coerceIn(0f, 1f).pow(2.4f)
            val popA = safeEffectAlpha((1f - bt * 0.88f) * env)
            drawCircle(
                color = Color(0xFFFFF59D).copy(alpha = safeEffectAlpha(popA * 0.5f)),
                radius = maxR * 0.65f * ease,
                center = Offset(cx, cy),
                style = Stroke(width = 4.5f),
            )
            for (k in 0 until 16) {
                val ang = k * (2f * PI.toFloat() / 16f) + lane * 0.4f
                val r = maxR * ease * (0.72f + 0.28f * (k % 2))
                val tailR = (r - 20f).coerceAtLeast(0f)
                val grav = bt * bt * 48f
                drawLine(
                    color = (if (k % 2 == 0) primary else secondary).copy(alpha = popA),
                    start = Offset(cx + cos(ang) * tailR, cy + sin(ang) * tailR + grav * 0.7f),
                    end = Offset(cx + cos(ang) * r, cy + sin(ang) * r + grav),
                    strokeWidth = 4.8f,
                    cap = StrokeCap.Round,
                )
                drawCircle(
                    color = Color.White.copy(alpha = safeEffectAlpha(popA * 0.9f)),
                    radius = 3.2f,
                    center = Offset(cx + cos(ang) * r, cy + sin(ang) * r + grav),
                )
            }
        }
    }
}

private fun DrawScope.drawRedPacketRain(t: Float, env: Float, particles: List<EffectParticle>, paint: Paint) {
    drawRect(
        brush = Brush.radialGradient(
            listOf(Color(0xFFFF5252).copy(alpha = safeEffectAlpha(0.16f * env, 0.18f)), Color.Transparent),
            center = Offset(size.width * 0.5f, size.height * 0.38f),
            radius = (max(size.width, size.height) * 0.72f).coerceAtLeast(1f),
        ),
    )
    // Spinning traditional gold coins & sparkles interleaved with red envelopes
    particles.drop(22).forEach { p ->
        val lt = ((t - p.delay * 0.65f) / (1f - p.delay * 0.65f).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * (0.06f + p.x * 0.88f) + sin(lt * 7f + p.phase) * 30f
        val y = -30f + (size.height + 90f) * lt * (0.78f + 0.36f * p.vy)
        val spin = 0.35f + 0.65f * abs(cos(lt * 10f + p.phase))
        val r = 11f + p.size * 7f
        val a = safeEffectAlpha(sin(lt * PI.toFloat()).coerceIn(0f, 1f) * env)
        drawOval(
            color = Color(0xFFFFD740).copy(alpha = a),
            topLeft = Offset(x - r * spin, y - r),
            size = Size((r * 2f * spin).coerceAtLeast(2f), r * 2f),
        )
        drawOval(
            color = Color(0xFFFFF59D).copy(alpha = safeEffectAlpha(a * 0.85f)),
            topLeft = Offset(x - r * spin, y - r),
            size = Size((r * 2f * spin).coerceAtLeast(2f), r * 2f),
            style = Stroke(width = 2.4f),
        )
        // Inner square coin hole
        val holeW = (r * 0.55f * spin).coerceAtLeast(1.5f)
        val holeH = r * 0.55f
        drawRect(
            color = Color(0xFFD50000).copy(alpha = safeEffectAlpha(a * 0.75f)),
            topLeft = Offset(x - holeW * 0.5f, y - holeH * 0.5f),
            size = Size(holeW, holeH),
        )
    }
    // Raining festive red packets
    particles.take(26).forEach { p ->
        val lt = ((t - p.delay * 0.75f) / (1f - p.delay * 0.75f).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * (0.07f + p.x * 0.86f) + sin(lt * 5.5f + p.phase) * 34f
        val y = -48f + (size.height + 110f) * lt * (0.80f + 0.38f * p.vy)
        val a = safeEffectAlpha(sin(lt * PI.toFloat()).coerceIn(0f, 1f) * env)
        val px = 42f + p.size * 30f
        drawEmoji("🧧", x, y, px, a, paint, rotationDeg = sin(lt * 6f + p.phase) * 20f)
    }
}

private fun DrawScope.drawLanternFest(t: Float, env: Float, particles: List<EffectParticle>) {
    // Warm crimson-indigo New Year's Eve sky
    drawRect(Color(0xFF1A0B14).copy(alpha = safeEffectAlpha(0.42f * env, 0.44f)))

    // Drifting golden embers
    particles.drop(16).forEach { p ->
        val lt = ((t - p.delay * 0.5f) / (1f - p.delay * 0.5f).coerceAtLeast(0.3f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val x = size.width * (0.06f + p.x * 0.88f) + sin(lt * 6f + p.phase) * 24f
        val y = size.height * (1.02f - lt * (0.70f + 0.45f * p.vy))
        val twinkle = 0.45f + 0.55f * abs(sin(t * 9f + p.phase))
        drawCircle(
            color = Color(0xFFFFE57F).copy(alpha = safeEffectAlpha(twinkle * 0.75f * env)),
            radius = 3f + p.size * 4f,
            center = Offset(x, y),
        )
    }

    // 16 handcrafted glowing red lanterns with golden caps & swaying tassels
    particles.take(16).forEach { p ->
        val lt = ((t - p.delay * 0.75f) / (1f - p.delay * 0.75f).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
        if (lt <= 0f) return@forEach
        val sway = sin(lt * 4.5f + p.phase) * 28f
        val x = size.width * (0.10f + p.x * 0.80f) + sway
        val y = size.height * (1.08f - lt * (1.14f + 0.24f * p.vy))
        val a = safeEffectAlpha(sin(lt * PI.toFloat()).coerceIn(0f, 1f) * env)
        val rx = 20f + p.size * 15f
        val ry = rx * 1.18f

        // Warm outer halo
        drawCircle(
            brush = Brush.radialGradient(
                listOf(
                    Color(0xFFFFAB40).copy(alpha = safeEffectAlpha(a * 0.45f)),
                    Color(0xFFFF3D00).copy(alpha = safeEffectAlpha(a * 0.16f)),
                    Color.Transparent,
                ),
                center = Offset(x, y),
                radius = (ry * 2.1f).coerceAtLeast(8f),
            ),
            radius = ry * 2.1f,
            center = Offset(x, y),
        )
        // Lantern glowing body
        drawOval(
            brush = Brush.radialGradient(
                listOf(
                    Color(0xFFFFE082).copy(alpha = a),
                    Color(0xFFFF5252).copy(alpha = a),
                    Color(0xFFB71C1C).copy(alpha = safeEffectAlpha(a * 0.96f)),
                ),
                center = Offset(x, y + ry * 0.10f),
                radius = (ry * 1.15f).coerceAtLeast(6f),
            ),
            topLeft = Offset(x - rx, y - ry),
            size = Size(rx * 2f, ry * 2f),
        )
        // Curved golden lantern ribs
        drawOval(
            color = Color(0xFFFFD740).copy(alpha = safeEffectAlpha(a * 0.55f)),
            topLeft = Offset(x - rx * 0.48f, y - ry * 0.96f),
            size = Size(rx * 0.96f, ry * 1.92f),
            style = Stroke(width = 1.8f),
        )
        // Gold top & bottom caps
        val capW = rx * 0.95f
        val capH = (ry * 0.20f).coerceAtLeast(4f)
        drawRoundRect(
            color = Color(0xFFFFD740).copy(alpha = a),
            topLeft = Offset(x - capW * 0.5f, y - ry - capH * 0.35f),
            size = Size(capW, capH),
            cornerRadius = CornerRadius(3f, 3f),
        )
        drawRoundRect(
            color = Color(0xFFFFD740).copy(alpha = a),
            topLeft = Offset(x - capW * 0.45f, y + ry - capH * 0.65f),
            size = Size(capW * 0.90f, capH),
            cornerRadius = CornerRadius(3f, 3f),
        )
        // Swaying golden tassel underneath
        val tasselTilt = sin(lt * 7f + p.phase) * 9f
        drawLine(
            color = Color(0xFFFFD740).copy(alpha = safeEffectAlpha(a * 0.85f)),
            start = Offset(x, y + ry + capH * 0.25f),
            end = Offset(x + tasselTilt, y + ry + ry * 0.72f),
            strokeWidth = 3f,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawSparkler(t: Float, env: Float, particles: List<EffectParticle>) {
    drawRect(Color(0xFF0E0D1B).copy(alpha = safeEffectAlpha(0.36f * env, 0.38f)))

    // Long-exposure glowing ribbon trail behind the sparkler tip
    val trailSamples = 28
    val trailStep = 0.014f
    for (s in 0 until trailSamples) {
        val t0 = (t - (s + 1) * trailStep).coerceAtLeast(0f)
        val t1 = (t - s * trailStep).coerceAtLeast(0f)
        if (t1 <= t0) continue
        val p0 = sparklerTracePoint(t0)
        val p1 = sparklerTracePoint(t1)
        val decay = (1f - s.toFloat() / trailSamples).coerceIn(0f, 1f)
        val a = safeEffectAlpha(decay * decay * 0.85f * env)
        val x0 = p0.x * size.width
        val y0 = p0.y * size.height
        val x1 = p1.x * size.width
        val y1 = p1.y * size.height
        drawLine(
            color = Color(0xFFFFB74D).copy(alpha = safeEffectAlpha(a * 0.55f)),
            start = Offset(x0, y0),
            end = Offset(x1, y1),
            strokeWidth = 14f * decay + 2f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = Color(0xFFFFF9C4).copy(alpha = a),
            start = Offset(x0, y0),
            end = Offset(x1, y1),
            strokeWidth = 5.5f * decay + 1.5f,
            cap = StrokeCap.Round,
        )
    }

    // Current sparkler tip & slender wand
    val tip = sparklerTracePoint(t)
    val tx = tip.x * size.width
    val ty = tip.y * size.height
    drawLine(
        color = Color(0xFFBDBDBD).copy(alpha = safeEffectAlpha(0.85f * env)),
        start = Offset(tx, ty),
        end = Offset(tx + 96f, ty + 148f),
        strokeWidth = 4.5f,
        cap = StrokeCap.Round,
    )

    // Incandescent core glow
    val corePulse = 0.85f + 0.15f * sin(t * 70f)
    val haloR = 72f * corePulse
    drawCircle(
        brush = Brush.radialGradient(
            listOf(
                Color.White.copy(alpha = env),
                Color(0xFFFFF59D).copy(alpha = safeEffectAlpha(0.85f * env)),
                Color(0xFFFFAB40).copy(alpha = safeEffectAlpha(0.32f * env)),
                Color.Transparent,
            ),
            center = Offset(tx, ty),
            radius = haloR.coerceAtLeast(8f),
        ),
        radius = haloR,
        center = Offset(tx, ty),
    )

    // 36 crackling needle-sparks radiating outward with gravity droop
    particles.take(36).forEachIndexed { idx, p ->
        val cycle = ((t * 5.2f + p.delay * 2.5f + idx * 0.03f) % 1f)
        val ang = p.phase + idx * 0.31f + sin(t * 8f) * 0.25f
        val speed = 64f + p.size * 78f
        val dist = speed * cycle
        val tail = (dist - 22f).coerceAtLeast(0f)
        val grav = cycle * cycle * 46f
        val sx = tx + cos(ang) * tail
        val sy = ty + sin(ang) * tail + grav * 0.65f
        val ex = tx + cos(ang) * dist
        val ey = ty + sin(ang) * dist + grav
        val sparkA = safeEffectAlpha((1f - cycle * 0.90f) * env)
        val c = when (idx % 3) {
            0 -> Color.White
            1 -> Color(0xFFFFF176)
            else -> Color(0xFFFFB74D)
        }
        drawLine(c.copy(alpha = sparkA), Offset(sx, sy), Offset(ex, ey), strokeWidth = 3f, cap = StrokeCap.Round)
        if (cycle > 0.55f && idx % 3 == 0) {
            drawCircle(Color.White.copy(alpha = sparkA), radius = 2.8f, center = Offset(ex, ey))
        }
    }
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
