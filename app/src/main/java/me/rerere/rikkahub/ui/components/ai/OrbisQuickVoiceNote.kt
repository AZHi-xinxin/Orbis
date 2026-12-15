package me.rerere.rikkahub.ui.components.ai

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.data.model.OrbisVoicePcmBuffer
import kotlin.math.sqrt

internal enum class QuickVoiceZone {
    REVIEW,
    CANCEL,
    DIRECT_SEND,
}

internal enum class QuickVoiceReleaseAction {
    CANCELLED,
    OPEN_REVIEW,
    SEND_DIRECTLY,
}

internal class QuickVoiceNoteCaptured(
    val buffer: OrbisVoicePcmBuffer,
    val initialTranscript: String,
    val originalTranscript: String,
    val elapsedSeconds: Int,
    val usesAsr: Boolean,
    val initialNotice: String? = null,
)

internal fun canQuickRecordVoiceNote(
    asrAvailable: Boolean,
    nativeAudioCapable: Boolean,
    audioAnalysisCapable: Boolean,
): Boolean = asrAvailable || nativeAudioCapable || audioAnalysisCapable

internal fun canDirectSendVoiceNoteWithoutTranscript(
    nativeAudioCapable: Boolean,
    audioAnalysisCapable: Boolean,
): Boolean = nativeAudioCapable || audioAnalysisCapable

/**
 * Pure geometry resolver matching WeChat-style bottom 3-zone hold-to-record overlay:
 * - Bottom arc (default hold area): REVIEW ("松手 核对文字")
 * - Left tilted pill / upper-left area: CANCEL ("松手 取消")
 * - Right tilted pill / upper-right area: DIRECT_SEND ("松手 直接发送 · 无需核对")
 */
internal fun resolveQuickVoiceZone(
    windowX: Float,
    windowY: Float,
    viewportWidth: Float,
    viewportHeight: Float,
): QuickVoiceZone {
    if (viewportWidth <= 0f || viewportHeight <= 0f) return QuickVoiceZone.REVIEW
    val normX = (windowX / viewportWidth).coerceIn(0f, 1f)
    val normY = (windowY / viewportHeight).coerceIn(0f, 1f)
    // Bottom-center resting arc always stays in REVIEW (default safe zone).
    if (normY >= 0.89f) return QuickVoiceZone.REVIEW
    if (normY >= 0.83f && normX in 0.22f..0.78f) return QuickVoiceZone.REVIEW
    // Upper or lateral zones map left -> CANCEL, right -> DIRECT_SEND, narrow middle -> REVIEW.
    return when {
        normX < 0.45f -> QuickVoiceZone.CANCEL
        normX > 0.55f -> QuickVoiceZone.DIRECT_SEND
        else -> QuickVoiceZone.REVIEW
    }
}

internal fun decideQuickVoiceReleaseAction(
    zone: QuickVoiceZone,
    autoStoppedByLimit: Boolean,
    hasAudio: Boolean,
): QuickVoiceReleaseAction {
    if (!hasAudio || zone == QuickVoiceZone.CANCEL) return QuickVoiceReleaseAction.CANCELLED
    // Never auto-send behind the user's back when the 2-minute limit fires before release.
    if (autoStoppedByLimit) return QuickVoiceReleaseAction.OPEN_REVIEW
    return when (zone) {
        QuickVoiceZone.DIRECT_SEND -> QuickVoiceReleaseAction.SEND_DIRECTLY
        QuickVoiceZone.REVIEW -> QuickVoiceReleaseAction.OPEN_REVIEW
        QuickVoiceZone.CANCEL -> QuickVoiceReleaseAction.CANCELLED
    }
}

/** Normalized [0f, 1f] speaking energy from PCM16 LE bytes for live waveform visualization. */
internal fun computePcmNormalizedLevel(pcm16Le: ByteArray): Float {
    val samples = pcm16Le.size / 2
    if (samples <= 0) return 0f
    var sumSquares = 0.0
    var i = 0
    while (i + 1 < pcm16Le.size) {
        val lo = pcm16Le[i].toInt() and 0xFF
        val hi = pcm16Le[i + 1].toInt()
        val sample = (hi shl 8) or lo
        val normalized = sample / 32768.0
        sumSquares += normalized * normalized
        i += 2
    }
    val rms = sqrt(sumSquares / samples).toFloat()
    // Gentle sqrt boost so conversational speech visibly animates the bars without clipping.
    return sqrt((rms * 4.5f).coerceIn(0f, 1f))
}

/**
 * Fallback raw 16kHz PCM16 mono recorder used ONLY when no ASR provider is configured
 * but the assistant/model supports native audio input or independent audio analysis.
 */
internal class OrbisRawPcmRecorder {
    private var audioRecord: AudioRecord? = null
    private var readJob: Job? = null

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope, onPcm: (ByteArray, Int) -> Unit): Boolean {
        stop()
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false
        val bufferBytes = maxOf(minBuf * 2, sampleRate / 5 * 2)
        val record = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, bufferBytes)
            ?: createAudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, bufferBytes)
            ?: return false
        return try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { record.release() }
                false
            } else {
                audioRecord = record
                readJob = scope.launch(Dispatchers.IO) {
                    val chunk = ByteArray(3200) // 100ms @ 16kHz PCM16
                    while (isActive) {
                        val read = runCatching { record.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                        if (read > 0) {
                            onPcm(chunk.copyOf(read), sampleRate)
                        } else if (read < 0) {
                            break
                        }
                    }
                }
                true
            }
        } catch (_: Throwable) {
            runCatching { record.release() }
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, sampleRate: Int, bufferBytes: Int): AudioRecord? {
        return runCatching {
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
    }

    fun stop() {
        readJob?.cancel()
        readJob = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
            }
            runCatching { rec.release() }
        }
    }
}

private object FullScreenQuickVoicePopupPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset.Zero
}

private val QuickVoiceOverlayBackdropBrush = Brush.verticalGradient(
    0.00f to Color.Black.copy(alpha = 0.36f),
    0.28f to Color.Black.copy(alpha = 0.50f),
    0.58f to Color.Black.copy(alpha = 0.68f),
    0.82f to Color.Black.copy(alpha = 0.80f),
    1.00f to Color.Black.copy(alpha = 0.86f),
)

@Composable
internal fun OrbisQuickVoiceOverlay(
    zone: QuickVoiceZone,
    elapsedSeconds: Int,
    waveLevels: List<Float>,
    directSending: Boolean,
    directSendHint: String,
) {
    // Capture the host Activity's full edge-to-edge root bounds and nav-bar inset outside the Popup
    // so anchoring inside bottom ChatInput never centers the overlay off-screen or leaves a top seam.
    val hostRootView = LocalView.current.rootView
    val density = LocalDensity.current
    val hostNavBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
    val overlaySizeModifier = if (hostRootView.width > 0 && hostRootView.height > 0) {
        with(density) {
            Modifier.requiredSize(
                width = hostRootView.width.toDp(),
                height = hostRootView.height.toDp(),
            )
        }
    } else {
        Modifier.fillMaxSize()
    }

    // focusable = false is essential so the active hold-and-slide pointer stream is never interrupted.
    Popup(
        popupPositionProvider = FullScreenQuickVoicePopupPositionProvider,
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            clippingEnabled = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(
            modifier = overlaySizeModifier
                .background(QuickVoiceOverlayBackdropBrush)
                .testTag("orbis-quick-voice-overlay"),
        ) {
            if (directSending) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Color(0xEE222428),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .testTag("orbis-quick-voice-sending"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF95EC69),
                        )
                        Text(
                            text = "正在完成语音处理并发送…",
                            color = Color.White,
                            fontSize = 14.sp,
                        )
                    }
                }
            } else {
                // Center WeChat-style speech bubble with live waveform & pointer hint.
                val bubbleColor = when (zone) {
                    QuickVoiceZone.CANCEL -> Color(0xFFFA5151)
                    QuickVoiceZone.REVIEW -> Color(0xFF95EC69)
                    QuickVoiceZone.DIRECT_SEND -> Color(0xFF38B6FF)
                }
                val waveColor = when (zone) {
                    QuickVoiceZone.CANCEL -> Color(0xFF4A1212)
                    QuickVoiceZone.REVIEW -> Color(0xFF1E3A1E)
                    QuickVoiceZone.DIRECT_SEND -> Color(0xFF0A2A43)
                }
                val bubbleWidth = when (zone) {
                    QuickVoiceZone.CANCEL -> 112.dp
                    QuickVoiceZone.REVIEW -> 186.dp
                    QuickVoiceZone.DIRECT_SEND -> 208.dp
                }
                val bubbleAlignment = when (zone) {
                    QuickVoiceZone.CANCEL -> Alignment.CenterStart
                    QuickVoiceZone.REVIEW -> Alignment.Center
                    QuickVoiceZone.DIRECT_SEND -> Alignment.CenterEnd
                }
                val bubbleSidePadding = when (zone) {
                    QuickVoiceZone.CANCEL -> Modifier.padding(start = 36.dp)
                    QuickVoiceZone.REVIEW -> Modifier
                    QuickVoiceZone.DIRECT_SEND -> Modifier.padding(end = 36.dp)
                }

                Column(
                    modifier = Modifier
                        .align(bubbleAlignment)
                        .then(bubbleSidePadding)
                        .padding(bottom = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .width(bubbleWidth)
                            .height(86.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(bubbleColor)
                            .testTag("orbis-quick-voice-bubble-${zone.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            QuickVoiceWaveform(
                                levels = waveLevels,
                                barColor = waveColor,
                                barCount = if (zone == QuickVoiceZone.CANCEL) 10 else 18,
                                modifier = Modifier
                                    .width(bubbleWidth - 36.dp)
                                    .height(28.dp),
                            )
                            val remaining = (120 - elapsedSeconds).coerceAtLeast(0)
                            val timeLabel = if (remaining in 1..10) {
                                "还剩 ${remaining} 秒"
                            } else {
                                "%d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60)
                            }
                            Text(
                                text = timeLabel,
                                color = waveColor.copy(alpha = 0.82f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    // Downward speech-bubble pointer triangle
                    Canvas(modifier = Modifier.size(width = 16.dp, height = 9.dp)) {
                        val path = Path().apply {
                            moveTo(0f, 0f)
                            lineTo(size.width, 0f)
                            lineTo(size.width / 2f, size.height)
                            close()
                        }
                        drawPath(path, color = bubbleColor)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = when (zone) {
                            QuickVoiceZone.CANCEL -> "松手 取消"
                            QuickVoiceZone.REVIEW -> "松手 核对文字"
                            QuickVoiceZone.DIRECT_SEND -> "松手 直接发送"
                        },
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag("orbis-quick-voice-status"),
                    )
                    if (zone == QuickVoiceZone.DIRECT_SEND && directSendHint.isNotBlank()) {
                        Text(
                            text = directSendHint,
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                }

                // Bottom action arc & twin tilted capsules matching WeChat layout
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val cancelScale by animateFloatAsState(
                        targetValue = if (zone == QuickVoiceZone.CANCEL) 1.07f else 1f,
                        label = "quick_voice_cancel_scale",
                    )
                    val sendScale by animateFloatAsState(
                        targetValue = if (zone == QuickVoiceZone.DIRECT_SEND) 1.07f else 1f,
                        label = "quick_voice_send_scale",
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Left tilted pill: Cancel
                        Surface(
                            shape = RoundedCornerShape(36.dp),
                            color = if (zone == QuickVoiceZone.CANCEL) Color(0xFFF2F2F2) else Color(0xCC3C3C3E),
                            modifier = Modifier
                                .weight(1f)
                                .height(68.dp)
                                .rotate(-9f)
                                .scale(cancelScale)
                                .testTag("orbis-quick-voice-pill-cancel"),
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                Text(
                                    text = "取消",
                                    color = if (zone == QuickVoiceZone.CANCEL) Color(0xFF1F1F1F) else Color.White.copy(alpha = 0.85f),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        // Right tilted pill: Direct send without review
                        Surface(
                            shape = RoundedCornerShape(36.dp),
                            color = if (zone == QuickVoiceZone.DIRECT_SEND) Color(0xFFF2F2F2) else Color(0xCC3C3C3E),
                            modifier = Modifier
                                .weight(1f)
                                .height(68.dp)
                                .rotate(9f)
                                .scale(sendScale)
                                .testTag("orbis-quick-voice-pill-direct-send"),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 10.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "无需核对 直接发送",
                                    color = if (zone == QuickVoiceZone.DIRECT_SEND) Color(0xFF1F1F1F) else Color.White.copy(alpha = 0.88f),
                                    fontSize = 14.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                )
                                Text(
                                    text = "滑到这里松手发出",
                                    color = if (zone == QuickVoiceZone.DIRECT_SEND) Color(0xFF4A4A4A) else Color.White.copy(alpha = 0.62f),
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    // Bottom center dome arc (active when hovering default REVIEW area)
                    val arcHighlighted = zone == QuickVoiceZone.REVIEW
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(106.dp + hostNavBottomDp)
                            .testTag("orbis-quick-voice-bottom-arc"),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val domeColor = if (arcHighlighted) Color(0xFFDCDCDC) else Color(0xCC343436)
                            val arcTop = 10.dp.toPx()
                            drawOval(
                                color = domeColor,
                                topLeft = Offset(-size.width * 0.22f, arcTop),
                                size = Size(size.width * 1.44f, size.height * 2.2f),
                            )
                        }
                        Column(
                            modifier = Modifier
                                .padding(top = 28.dp, bottom = hostNavBottomDp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Voice,
                                contentDescription = null,
                                tint = if (arcHighlighted) Color(0xFF222222) else Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = "松手进入核对",
                                color = if (arcHighlighted) Color(0xFF222222) else Color.White.copy(alpha = 0.7f),
                                fontSize = 12.sp,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickVoiceWaveform(
    levels: List<Float>,
    barColor: Color,
    barCount: Int,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (barCount <= 0) return@Canvas
        val spacing = size.width / (barCount * 2f - 1f)
        val barWidth = spacing.coerceAtLeast(2f)
        val minBarHeight = (size.height * 0.16f).coerceAtLeast(3f)
        val centerIdx = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val raw = levels.getOrNull(levels.size - barCount + i) ?: 0.15f
            val distNorm = if (centerIdx > 0f) kotlin.math.abs(i - centerIdx) / centerIdx else 0f
            // Taper edges gently like WeChat's waveform silhouette.
            val envelope = (1f - distNorm * 0.55f).coerceIn(0.35f, 1f)
            val barH = (minBarHeight + (size.height - minBarHeight) * raw.coerceIn(0f, 1f) * envelope)
                .coerceIn(minBarHeight, size.height)
            val left = i * spacing * 2f
            val top = (size.height - barH) / 2f
            drawRoundRect(
                color = barColor,
                topLeft = Offset(left, top),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}
