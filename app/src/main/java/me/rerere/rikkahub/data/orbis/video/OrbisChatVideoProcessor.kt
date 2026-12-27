package me.rerere.rikkahub.data.orbis.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.util.detectVideoMimeFromBytes
import me.rerere.ai.util.toCanonicalFileUriString
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.providers.transcribeCapturedVoice
import me.rerere.rikkahub.data.model.OrbisAttachmentMaterialFormat
import me.rerere.rikkahub.data.model.pcm16MonoWav
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object OrbisChatVideoLimits {
    const val MAX_IMPORT_BYTES = 150L * 1024L * 1024L // 150 MiB local safety guard
    const val MAX_AUDIO_TRANSCRIBE_DURATION_MS = 180_000L // Cap ASR audio extraction at 3 minutes
    const val ASR_CHUNK_DURATION_MS = 40_000L // Strictly <= 45s CapturedVoiceInput limit
    const val MAIN_FRAME_MAX_EDGE_PX = 768
    const val INSPECT_FRAME_MAX_EDGE_PX = 896
    const val THUMB_MAX_EDGE_PX = 480
    const val MAX_INSPECT_FRAMES = 6
    const val CACHE_DIR_NAME = "orbis-chat-video"
    const val CACHE_TTL_MS = 86_400_000L
    const val INSPECT_HANDLE_TTL_MS = 20 * 60_000L
    const val INSPECT_HANDLE_MAX_ENTRIES = 64
    const val INSPECT_HANDLE_PREFIX = "orbis-chat-video-frame://"
}

internal data class ChatVideoProbeInfo(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
    val fileSizeBytes: Long,
    val mimeType: String,
)

internal data class ExtractedVideoKeyFrame(
    val timestampMs: Long,
    val fileUrl: String,
)

internal data class ExtractedVideoFrameSet(
    val frames: List<ExtractedVideoKeyFrame>,
    val durationMs: Long,
)

internal data class ExtractedVideoAudioWav(
    val wavFile: File,
    val durationMs: Long,
    val truncatedByDurationCap: Boolean,
)

internal data class ExtractedVideoAudioAnalysis(
    val status: String,
    val modelName: String?,
    val observation: String = "",
    val transcript: String = "",
    val errorCode: String? = null,
    val truncatedByDurationCap: Boolean = false,
    val origin: String = "model",
)

internal data class ExtractedVideoSubtitleResult(
    val transcript: String,
    val asrLabel: String,
    val truncatedByDurationCap: Boolean,
)

/**
 * Pure-JVM frame count & visual-delta selection logic so every sampling rule is unit-testable.
 */
internal object OrbisChatVideoSampling {

    fun chooseFrameCount(rangeMs: Long): Int {
        val safeMs = rangeMs.coerceAtLeast(0L)
        return when {
            safeMs <= 2_000L -> 3
            safeMs <= 8_000L -> 4
            safeMs <= 16_000L -> 6
            safeMs <= 45_000L -> 8
            safeMs <= 90_000L -> 10
            else -> 12
        }
    }

    fun buildCandidateTimestampsMs(
        startMs: Long,
        endMs: Long,
        targetCount: Int,
        durationMs: Long = 0L,
    ): List<Long> {
        val safeStart = startMs.coerceAtLeast(0L)
        val safeEnd = max(safeStart, endMs)
        val span = safeEnd - safeStart
        if (span <= 250L || targetCount <= 1) {
            return listOf(safeStart)
        }
        val poolCount = min(28, max(targetCount * 2, targetCount + 6)).coerceAtLeast(targetCount)
        // Avoid sampling right at the final EOF millisecond where mobile hardware decoders often
        // return null or a faded/black terminal frame, while staying strictly inside [safeStart, safeEnd].
        val eofBackoff = if (durationMs <= 0L || safeEnd >= durationMs) min(180L, span / 4L) else 0L
        val effectiveEnd = max(safeStart, safeEnd - eofBackoff)
        val effectiveSpan = effectiveEnd - safeStart
        return (0 until poolCount).map { i ->
            val ratio = if (poolCount == 1) 0.0 else i.toDouble() / (poolCount - 1).toDouble()
            (safeStart + (effectiveSpan * ratio).toLong()).coerceIn(safeStart, safeEnd)
        }.distinct()
    }

    /**
     * Pure-JVM exact-seek timestamp generator for `orbis_video_inspect`: guarantees every
     * timestamp is strictly within `[startMs, endMs]`, sorted ascending, and bounded to
     * `1..targetCount`.
     */
    fun buildInspectTimestampsMs(
        startMs: Long,
        endMs: Long,
        targetCount: Int,
        durationMs: Long = 0L,
    ): List<Long> {
        val safeStart = startMs.coerceAtLeast(0L)
        val safeEnd = max(safeStart, endMs)
        val limit = targetCount.coerceIn(1, OrbisChatVideoLimits.MAX_INSPECT_FRAMES)
        val span = safeEnd - safeStart
        if (limit == 1 || span == 0L) {
            return listOf(safeStart)
        }
        val eofBackoff = if (durationMs > 0L && safeEnd >= durationMs) min(60L, span / 4L) else 0L
        val effectiveEnd = max(safeStart, safeEnd - eofBackoff)
        val effectiveSpan = effectiveEnd - safeStart
        if (effectiveSpan == 0L) return listOf(safeStart)
        return (0 until limit).map { i ->
            val ratio = i.toDouble() / (limit - 1).toDouble()
            (safeStart + (effectiveSpan * ratio).toLong()).coerceIn(safeStart, safeEnd)
        }.distinct()
    }

    /**
     * Picks up to [targetCount] indices from [signatures] (each a 16x16=256 luma array), always
     * covering start and end while prioritizing high scene/caption-change frames in between.
     */
    fun pickHighChangeIndices(signatures: List<IntArray>, targetCount: Int): List<Int> {
        val n = signatures.size
        if (n == 0) return emptyList()
        val limit = targetCount.coerceIn(1, 12)
        if (n <= limit) return (0 until n).toList()

        val selected = linkedSetOf<Int>()
        selected += 0
        val endAnchor = (n - 1 downTo 1).firstOrNull { !isNearBlackLumaSignature(signatures[it]) } ?: (n - 1)
        if (limit >= 2) selected += endAnchor
        if (limit >= 3 && n >= 3) {
            // Ensure coverage of the middle third or peak divergence from start/end
            var bestMid = endAnchor / 2
            var bestScore = -1.0
            for (i in 1 until endAnchor) {
                if (isNearBlackLumaSignature(signatures[i])) continue
                val score = min(lumaDistance(signatures[i], signatures[0]), lumaDistance(signatures[i], signatures[endAnchor]))
                if (score > bestScore) {
                    bestScore = score
                    bestMid = i
                }
            }
            if (bestMid in 1 until endAnchor) selected += bestMid
        }

        while (selected.size < limit) {
            var bestIdx = -1
            var bestScore = -1.0
            for (i in 0 until n) {
                if (i in selected) continue
                if (isNearBlackLumaSignature(signatures[i])) continue
                var minVisualDist = Double.MAX_VALUE
                var minIndexGap = Int.MAX_VALUE
                for (s in selected) {
                    val vd = lumaDistance(signatures[i], signatures[s])
                    if (vd < minVisualDist) minVisualDist = vd
                    val gap = abs(i - s)
                    if (gap < minIndexGap) minIndexGap = gap
                }
                val score = minVisualDist + minIndexGap * 0.35
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx < 0) {
                // Fallback if every remaining candidate is dark/black
                bestIdx = (0 until n).firstOrNull { it !in selected } ?: break
            }
            selected += bestIdx
        }
        return selected.sorted()
    }

    /**
     * Detects near-black / blank EOF frames (95%+ pixels below luma 10 and max luma below 18)
     * so dynamic keyframe selection prefers real visible frames over black fade-outs.
     */
    fun isNearBlackLumaSignature(sig: IntArray): Boolean {
        if (sig.isEmpty()) return false
        var darkCount = 0
        var maxLuma = 0
        for (v in sig) {
            if (v < 10) darkCount++
            if (v > maxLuma) maxLuma = v
        }
        return maxLuma < 18 && darkCount * 100 >= sig.size * 95
    }

    fun lumaDistance(a: IntArray, b: IntArray): Double {
        val len = min(a.size, b.size)
        if (len == 0) return 0.0
        var sum = 0L
        var maxQuarter = 0L
        val quarterSize = max(1, len / 4)
        var qSum = 0L
        for (i in 0 until len) {
            val d = abs(a[i] - b[i])
            sum += d
            qSum += d
            if ((i + 1) % quarterSize == 0) {
                if (qSum > maxQuarter) maxQuarter = qSum
                qSum = 0L
            }
        }
        val meanAll = sum.toDouble() / len.toDouble()
        val topQuarterMean = maxQuarter.toDouble() / quarterSize.toDouble()
        return 0.6 * meanAll + 0.4 * topQuarterMean
    }

    /**
     * Snaps requested timestamps ONLY to actual container video frame PTS values strictly inside
     * `[startMs, endMs]`. Returns empty (fail-closed) when no real frame exists inside `[startMs, endMs]`
     * (for instance, a short slice falling between two frames of a low-FPS stream).
     */
    fun snapTimestampsToActualFramePts(
        requestedTimestampsMs: List<Long>,
        actualFramePtsMs: List<Long>,
        startMs: Long,
        endMs: Long,
    ): List<Long> {
        if (endMs < startMs) return emptyList()
        val inBounds = actualFramePtsMs.asSequence()
            .filter { it in startMs..endMs }
            .distinct()
            .sorted()
            .toList()
        if (inBounds.isEmpty() || requestedTimestampsMs.isEmpty()) return emptyList()
        return requestedTimestampsMs.map { req ->
            val idx = inBounds.binarySearch(req)
            if (idx >= 0) {
                inBounds[idx]
            } else {
                val ins = -idx - 1
                when {
                    ins <= 0 -> inBounds.first()
                    ins >= inBounds.size -> inBounds.last()
                    else -> {
                        val prev = inBounds[ins - 1]
                        val next = inBounds[ins]
                        if (req - prev <= next - req) prev else next
                    }
                }
            }
        }.distinct().sorted()
    }

    /**
     * Microsecond-precision counterpart of [snapTimestampsToActualFramePts]: snaps requested
     * timestamps ONLY to exact container video frame PTS values (in microseconds) strictly inside
     * `[startUs, endUs]`. Preserving microseconds avoids rounding a VFR boundary frame (e.g.
     * `1_000_800 us`) down to `1_000_000 us` where `OPTION_CLOSEST` could pick an out-of-range
     * frame at `999_900 us`.
     */
    fun snapTimestampsUsToActualFramePtsUs(
        requestedTimestampsUs: List<Long>,
        actualFramePtsUs: List<Long>,
        startUs: Long,
        endUs: Long,
    ): List<Long> {
        if (endUs < startUs) return emptyList()
        val inBounds = actualFramePtsUs.asSequence()
            .filter { it in startUs..endUs }
            .distinct()
            .sorted()
            .toList()
        if (inBounds.isEmpty() || requestedTimestampsUs.isEmpty()) return emptyList()
        return requestedTimestampsUs.map { req ->
            val idx = inBounds.binarySearch(req)
            if (idx >= 0) {
                inBounds[idx]
            } else {
                val ins = -idx - 1
                when {
                    ins <= 0 -> inBounds.first()
                    ins >= inBounds.size -> inBounds.last()
                    else -> {
                        val prev = inBounds[ins - 1]
                        val next = inBounds[ins]
                        if (req - prev <= next - req) prev else next
                    }
                }
            }
        }.distinct().sorted()
    }

    internal data class AudioTranscribeRangeMs(
        val startMs: Long,
        val endMs: Long,
        val truncatedByDurationCap: Boolean,
    )

    /**
     * Resolves the strictly bounded, non-empty closed `[startMs, endMs]` intersection for keyframe
     * extraction (video frame extraction includes boundary frames up to `endMs`, whereas audio
     * transcription uses half-open `[startMs, endMs)` sample clipping) against the live probed
     * container duration:
     * - Rejects negative bounds, inverted non-zero bounds (`endMs <= startMs`), and empty
     *   intersections (`requestedStartMs >= probeDurationMs` when duration > 0).
     * - When `probeDurationMs <= 0` (live probe returned unknown duration 0), preserves an explicit
     *   valid selection (`0 <= startMs < endMs`) instead of clamping to `0..0`, and rejects `0..0`.
     */
    fun resolveKeyframeExtractionRangeMs(
        probeDurationMs: Long,
        requestedStartMs: Long,
        requestedEndMs: Long,
    ): Pair<Long, Long>? {
        if (requestedStartMs < 0L || requestedEndMs < 0L) return null
        if (requestedEndMs > 0L && requestedEndMs <= requestedStartMs) return null
        if (probeDurationMs > 0L) {
            if (requestedStartMs >= probeDurationMs) return null
            val end = if (requestedEndMs > 0L) min(requestedEndMs, probeDurationMs) else probeDurationMs
            return if (end > requestedStartMs) requestedStartMs to end else null
        }
        return if (requestedEndMs > requestedStartMs) requestedStartMs to requestedEndMs else null
    }

    /**
     * Resolves a strictly bounded, non-empty `[startMs, endMs)` audio transcription window.
     * Returns `null` (fail-closed) whenever bounds are invalid or collapse to empty — NEVER
     * clamps a human trim window (e.g. 1000..3000ms) down to `0..0` when container duration is 0.
     */
    fun resolveAudioTranscribeRangeMs(
        probeDurationMs: Long,
        requestedStartMs: Long,
        requestedEndMs: Long,
        maxTranscribeDurationMs: Long = OrbisChatVideoLimits.MAX_AUDIO_TRANSCRIBE_DURATION_MS,
    ): AudioTranscribeRangeMs? {
        if (requestedStartMs < 0L || maxTranscribeDurationMs <= 0L) return null
        if (requestedEndMs > 0L && requestedEndMs <= requestedStartMs) return null

        val safeStart: Long
        val rawEnd: Long
        if (probeDurationMs > 0L) {
            if (requestedStartMs >= probeDurationMs) return null
            safeStart = requestedStartMs.coerceIn(0L, probeDurationMs)
            rawEnd = if (requestedEndMs > 0L) {
                requestedEndMs.coerceIn(safeStart, probeDurationMs)
            } else {
                probeDurationMs
            }
        } else {
            // Container duration unknown (0): preserve explicit valid trim bounds, fail closed when
            // neither container nor caller provides a valid upper bound (including 0..0).
            if (requestedEndMs > requestedStartMs) {
                safeStart = requestedStartMs
                rawEnd = requestedEndMs
            } else {
                return null
            }
        }
        if (rawEnd <= safeStart) return null
        val cappedEnd = min(rawEnd, safeStart + maxTranscribeDurationMs)
        if (cappedEnd <= safeStart) return null
        return AudioTranscribeRangeMs(
            startMs = safeStart,
            endMs = cappedEnd,
            truncatedByDurationCap = rawEnd > cappedEnd,
        )
    }

    /**
     * Clips a decoded PCM16-LE interleaved audio block `[blockStartUs, blockEndUs)` strictly to
     * `[rangeStartUs, rangeEndUs)` at exact sample boundaries so codec frames straddling a trim
     * boundary never leak outside-range audio into ASR.
     * Strict fail-closed: `rangeEndUs <= rangeStartUs` (including `0..0`) ALWAYS returns empty.
     */
    fun clipDecodedAudioBlockToRange(
        pcm16Le: ByteArray,
        blockStartUs: Long,
        sampleRate: Int,
        channels: Int,
        rangeStartUs: Long,
        rangeEndUs: Long,
    ): ByteArray {
        if (pcm16Le.isEmpty() || sampleRate <= 0 || channels <= 0) return ByteArray(0)
        if (rangeStartUs < 0L || rangeEndUs <= rangeStartUs) return ByteArray(0)
        val frameBytes = channels * 2
        val totalFrames = pcm16Le.size / frameBytes
        if (totalFrames <= 0) return ByteArray(0)

        val blockDurationUs = (totalFrames.toLong() * 1_000_000L) / sampleRate.toLong()
        val blockEndUs = blockStartUs + blockDurationUs
        if (blockEndUs <= rangeStartUs) return ByteArray(0)
        if (blockStartUs >= rangeEndUs) return ByteArray(0)

        val skipFrames = if (blockStartUs < rangeStartUs) {
            val deltaUs = rangeStartUs - blockStartUs
            ((deltaUs * sampleRate.toLong() + 999_999L) / 1_000_000L).toInt().coerceIn(0, totalFrames)
        } else 0

        val keepEndFrames = if (blockEndUs > rangeEndUs) {
            val allowedUs = rangeEndUs - blockStartUs
            ((allowedUs * sampleRate.toLong()) / 1_000_000L).toInt().coerceIn(0, totalFrames)
        } else totalFrames

        if (keepEndFrames <= skipFrames) return ByteArray(0)
        return pcm16Le.copyOfRange(skipFrames * frameBytes, keepEndFrames * frameBytes)
    }
}

/**
 * In-memory transient handle store for Phase 2 `orbis_video_inspect` frames.
 * Scoped strictly to (assistantId, conversationId) with TTL so historical tool outputs never bloat.
 */
internal object OrbisChatVideoInspectStore {
    private data class Entry(
        val assistantId: String,
        val conversationId: String,
        val file: File,
        val createdAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(assistantId: String, conversationId: String, file: File): String {
        prune()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(assistantId, conversationId, file, System.currentTimeMillis())
        return "${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}$token"
    }

    fun resolveFileUrl(assistantId: String, conversationId: String, handleUrl: String): String? {
        if (!handleUrl.startsWith(OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX)) return null
        val token = handleUrl.removePrefix(OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX)
        val entry = entries[token] ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > OrbisChatVideoLimits.INSPECT_HANDLE_TTL_MS) {
            entries.remove(token)
            return null
        }
        if (entry.assistantId != assistantId || entry.conversationId != conversationId) return null
        if (!entry.file.isFile || entry.file.length() <= 0L) return null
        return entry.file.toCanonicalFileUriString()
    }

    fun clearForTest() {
        entries.clear()
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { (_, e) -> now - e.createdAtMs > OrbisChatVideoLimits.INSPECT_HANDLE_TTL_MS || !e.file.isFile }
        if (entries.size > OrbisChatVideoLimits.INSPECT_HANDLE_MAX_ENTRIES) {
            entries.entries.sortedBy { it.value.createdAtMs }
                .take(entries.size - OrbisChatVideoLimits.INSPECT_HANDLE_MAX_ENTRIES / 2)
                .forEach { entries.remove(it.key) }
        }
    }
}

internal object OrbisChatVideoProcessor {

    fun probeVideoFile(file: File): ChatVideoProbeInfo? {
        if (!file.isFile || file.length() <= 0L) return null
        val header = ByteArray(32)
        val n = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        val sniffedMime = detectVideoMimeFromBytes(header.copyOf(n.coerceAtLeast(0)), file.name) ?: "video/mp4"

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                ?.takeIf { it.startsWith("video/", ignoreCase = true) }
                ?: sniffedMime
            val swapped = rotation == 90 || rotation == 270
            ChatVideoProbeInfo(
                durationMs = durationMs.coerceAtLeast(0L),
                width = if (swapped) rawH else rawW,
                height = if (swapped) rawW else rawH,
                hasAudio = hasAudio,
                fileSizeBytes = file.length(),
                mimeType = mime,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun extractThumbnailFile(
        context: Context,
        file: File,
        atMs: Long = 0L,
    ): File? = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L) return@withContext null
        val cacheDir = cacheSubdir(context, file, "thumb_${atMs.coerceAtLeast(0L)}")
        val outFile = File(cacheDir, "thumb.jpg")
        if (outFile.isFile && outFile.length() > 0L) return@withContext outFile

        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        try {
            retriever.setDataSource(file.absolutePath)
            bitmap = retrieveScaledFrame(
                retriever = retriever,
                timeUs = atMs.coerceAtLeast(0L) * 1000L,
                option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxEdge = OrbisChatVideoLimits.THUMB_MAX_EDGE_PX,
            ) ?: retrieveScaledFrame(
                retriever = retriever,
                timeUs = 0L,
                option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxEdge = OrbisChatVideoLimits.THUMB_MAX_EDGE_PX,
            )
            if (bitmap != null && saveBitmapJpeg(bitmap, outFile, 80)) outFile else null
        } catch (_: Exception) {
            null
        } finally {
            bitmap?.recycle()
            runCatching { retriever.release() }
        }
    }

    /**
     * Deterministically extracts dynamic high-change keyframes for [startMs, endMs] and caches them
     * on disk so in-turn tool continuations send byte-identical frames.
     */
    suspend fun extractKeyFrames(
        context: Context,
        file: File,
        startMs: Long,
        endMs: Long,
        targetCount: Int? = null,
        maxEdgePx: Int = OrbisChatVideoLimits.MAIN_FRAME_MAX_EDGE_PX,
        exactSeek: Boolean = false,
        strictBounds: Boolean = exactSeek,
    ): ExtractedVideoFrameSet = withContext(Dispatchers.IO) {
        val probe = probeVideoFile(file) ?: error("无法读取视频元数据")
        val resolvedRange = OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(
            probeDurationMs = probe.durationMs,
            requestedStartMs = startMs,
            requestedEndMs = endMs,
        ) ?: return@withContext ExtractedVideoFrameSet(emptyList(), probe.durationMs)
        val (clampedStart, clampedEnd) = resolvedRange
        // Whenever live probe duration is unknown (0), force strict container PTS verification so
        // frames are ONLY extracted from verified in-range timestamps (failing closed if unavailable).
        val effectiveStrictBounds = strictBounds || probe.durationMs <= 0L
        val effectiveTarget = (targetCount ?: OrbisChatVideoSampling.chooseFrameCount(clampedEnd - clampedStart))
            .coerceIn(1, 12)

        val cacheDir = cacheSubdir(
            context = context,
            file = file,
            tag = "kf_${clampedStart}_${clampedEnd}_${effectiveTarget}_${maxEdgePx}_${if (exactSeek) "ex" else "dy"}_${if (effectiveStrictBounds) "sb" else "ns"}",
        )
        val manifest = File(cacheDir, "manifest.txt")
        if (manifest.isFile) {
            val cached = readCachedManifest(cacheDir, manifest)
            if (cached != null && cached.all { it.timestampMs in clampedStart..clampedEnd }) {
                return@withContext ExtractedVideoFrameSet(cached, probe.durationMs)
            }
        }

        val candidates = OrbisChatVideoSampling.buildCandidateTimestampsMs(
            startMs = clampedStart,
            endMs = clampedEnd,
            targetCount = effectiveTarget,
            durationMs = probe.durationMs,
        )
        val rawInspect = if (exactSeek) {
            OrbisChatVideoSampling.buildInspectTimestampsMs(
                startMs = clampedStart,
                endMs = clampedEnd,
                targetCount = effectiveTarget,
                durationMs = probe.durationMs,
            )
        } else emptyList()
        val rangeStartUs = clampedStart.coerceAtLeast(0L) * 1000L
        val rangeEndUs = max(clampedStart, clampedEnd).coerceAtLeast(0L) * 1000L
        val scanAnchorsMs = if (exactSeek) rawInspect else candidates
        val actualInRangePtsUs: List<Long>? = if (effectiveStrictBounds) {
            scanVideoFrameTimestampsUsInRange(file, clampedStart, clampedEnd, scanAnchorsMs)
        } else null
        if (effectiveStrictBounds && actualInRangePtsUs.isNullOrEmpty()) {
            // Fail closed: no verifiable real video frame exists inside [clampedStart, clampedEnd].
            return@withContext ExtractedVideoFrameSet(emptyList(), probe.durationMs)
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val effectiveCandidatesUs: List<Long> = if (effectiveStrictBounds && actualInRangePtsUs != null) {
                OrbisChatVideoSampling.snapTimestampsUsToActualFramePtsUs(
                    requestedTimestampsUs = candidates.map { it * 1000L },
                    actualFramePtsUs = actualInRangePtsUs,
                    startUs = rangeStartUs,
                    endUs = rangeEndUs,
                )
            } else candidates.map { it * 1000L }
            val chosenTimestampsUs: List<Long> = if (exactSeek) {
                if (effectiveStrictBounds && actualInRangePtsUs != null) {
                    OrbisChatVideoSampling.snapTimestampsUsToActualFramePtsUs(
                        requestedTimestampsUs = rawInspect.map { it * 1000L },
                        actualFramePtsUs = actualInRangePtsUs,
                        startUs = rangeStartUs,
                        endUs = rangeEndUs,
                    )
                } else rawInspect.map { it * 1000L }
            } else if (effectiveCandidatesUs.size <= effectiveTarget) {
                effectiveCandidatesUs
            } else {
                // Fast low-res visual scoring pass across candidate timestamps.
                // Under effectiveStrictBounds (trimmed or unknown-duration range), never use
                // OPTION_CLOSEST_SYNC which can jump to a sync keyframe outside [clampedStart, clampedEnd].
                val scoreSeekOption = if (effectiveStrictBounds) {
                    MediaMetadataRetriever.OPTION_CLOSEST
                } else {
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                }
                val scoredTsUs = mutableListOf<Long>()
                val signatures = mutableListOf<IntArray>()
                for (tsUs in effectiveCandidatesUs) {
                    val small = retrieveScaledFrame(
                        retriever = retriever,
                        timeUs = tsUs,
                        option = scoreSeekOption,
                        maxEdge = 64,
                    )
                    if (small != null) {
                        scoredTsUs += tsUs
                        signatures += bitmapLumaSignature16(small)
                        small.recycle()
                    }
                }
                if (scoredTsUs.isEmpty()) {
                    if (effectiveStrictBounds && actualInRangePtsUs != null) listOf(actualInRangePtsUs.first()) else listOf(rangeStartUs)
                } else {
                    OrbisChatVideoSampling.pickHighChangeIndices(signatures, effectiveTarget)
                        .map { scoredTsUs[it] }
                }
            }

            val extracted = mutableListOf<ExtractedVideoKeyFrame>()
            val usedPtsUs = mutableSetOf<Long>()
            for ((idx, rawTsUs) in chosenTimestampsUs.withIndex()) {
                val tsUs = rawTsUs.coerceIn(rangeStartUs, rangeEndUs)
                var actualTsUs = tsUs
                var bmp = retrieveScaledFrame(retriever, tsUs, MediaMetadataRetriever.OPTION_CLOSEST, maxEdgePx)
                if (bmp == null && effectiveStrictBounds && actualInRangePtsUs != null) {
                    // Retry ONLY using verified real container frame PTS (microseconds) strictly inside [rangeStartUs, rangeEndUs].
                    val neighbors = actualInRangePtsUs
                        .asSequence()
                        .filter { it != tsUs && it !in usedPtsUs }
                        .sortedBy { abs(it - tsUs) }
                        .take(3)
                        .toList()
                    for (neighborTsUs in neighbors) {
                        bmp = retrieveScaledFrame(retriever, neighborTsUs, MediaMetadataRetriever.OPTION_CLOSEST, maxEdgePx)
                        if (bmp != null) {
                            actualTsUs = neighborTsUs
                            break
                        }
                    }
                } else if (bmp == null && !effectiveStrictBounds) {
                    bmp = retrieveScaledFrame(retriever, tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxEdgePx)
                }
                // Guard against terminal EOF near-black frames on non-exact dynamic extraction:
                // step back briefly inside [rangeStartUs, rangeEndUs] to recover a real visible tail frame.
                if (!exactSeek &&
                    idx == chosenTimestampsUs.lastIndex &&
                    extracted.isNotEmpty() &&
                    bmp != null &&
                    OrbisChatVideoSampling.isNearBlackLumaSignature(bitmapLumaSignature16(bmp))
                ) {
                    val fallbackOffsetsUs = listOf(250_000L, 500_000L)
                    for (backUs in fallbackOffsetsUs) {
                        val candidateTsUs = (actualTsUs - backUs).coerceAtLeast(rangeStartUs)
                        val verifiedTsUs = if (effectiveStrictBounds && actualInRangePtsUs != null) {
                            actualInRangePtsUs.lastOrNull { it in rangeStartUs..candidateTsUs && it !in usedPtsUs }
                        } else {
                            candidateTsUs.takeIf { it !in usedPtsUs && it < actualTsUs }
                        } ?: continue
                        val retryBmp = retrieveScaledFrame(retriever, verifiedTsUs, MediaMetadataRetriever.OPTION_CLOSEST, maxEdgePx)
                        if (retryBmp != null && !OrbisChatVideoSampling.isNearBlackLumaSignature(bitmapLumaSignature16(retryBmp))) {
                            bmp?.recycle()
                            bmp = retryBmp
                            actualTsUs = verifiedTsUs
                            break
                        } else {
                            retryBmp?.recycle()
                        }
                    }
                }
                if (bmp != null && actualTsUs in rangeStartUs..rangeEndUs && (!effectiveStrictBounds || actualInRangePtsUs!!.binarySearch(actualTsUs) >= 0)) {
                    val actualTsMs = (actualTsUs / 1000L).coerceIn(clampedStart, clampedEnd)
                    val outFile = File(cacheDir, "frame_${idx}_${actualTsMs}_${actualTsUs % 1000L}.jpg")
                    val ok = saveBitmapJpeg(bmp, outFile, 82)
                    bmp.recycle()
                    if (ok) {
                        usedPtsUs += actualTsUs
                        extracted += ExtractedVideoKeyFrame(timestampMs = actualTsMs, fileUrl = outFile.toCanonicalFileUriString())
                    }
                } else {
                    bmp?.recycle()
                }
            }

            if (extracted.isNotEmpty()) {
                writeCachedManifest(manifest, extracted)
            }
            ExtractedVideoFrameSet(extracted, probe.durationMs)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Decodes video's audio track within [startMs, endMs] to 16 kHz mono PCM16 using native Android
     * MediaExtractor + MediaCodec, chunks into <= 40s segments, transcribes via the user's
     * configured ASR provider, and caches the result deterministically on disk.
     */
    suspend fun extractAndTranscribeSubtitles(
        context: Context,
        httpClient: OkHttpClient,
        asrProvider: ASRProviderSetting,
        file: File,
        startMs: Long,
        endMs: Long,
    ): ExtractedVideoSubtitleResult = withContext(Dispatchers.IO) {
        val probe = probeVideoFile(file) ?: error("无法读取视频信息")
        require(probe.hasAudio) { "该视频没有音轨" }

        val resolvedRange = OrbisChatVideoSampling.resolveAudioTranscribeRangeMs(
            probeDurationMs = probe.durationMs,
            requestedStartMs = startMs,
            requestedEndMs = endMs,
        ) ?: error("视频音轨选区无效或超出范围")
        val safeStart = resolvedRange.startMs
        val cappedEnd = resolvedRange.endMs
        val truncated = resolvedRange.truncatedByDurationCap

        val asrLabel = asrProvider.name.ifBlank { asrProvider::class.simpleName ?: "已配置语音识别" }
        val cacheDir = cacheSubdir(context, file, "sub_${safeStart}_${cappedEnd}_${asrProvider.id}")
        val cacheFile = File(cacheDir, "subtitles.txt")
        val truncationNote = "\n（注：为控制语音识别开销，已仅转写前 3 分钟音轨）"
        fun formatTranscriptWithTruncation(rawBody: String): String {
            val clean = rawBody.removeSuffix(truncationNote).trimEnd()
            return if (truncated) "$clean$truncationNote" else clean
        }
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            return@withContext ExtractedVideoSubtitleResult(
                transcript = formatTranscriptWithTruncation(cacheFile.readText()),
                asrLabel = asrLabel,
                truncatedByDurationCap = truncated,
            )
        }

        val pcm16k = decodeAudioTrackToPcm16kMono(file, safeStart, cappedEnd)
        require(pcm16k.size >= 3200) { "视频音轨为空或无法解码声音" }

        val chunkBytes = ((OrbisChatVideoLimits.ASR_CHUNK_DURATION_MS / 1000L) * 32_000L).toInt() and 0x7FFFFFFE
        val segments = mutableListOf<String>()
        var offset = 0
        var chunkIdx = 0
        while (offset < pcm16k.size) {
            val endOffset = min(pcm16k.size, offset + chunkBytes)
            val sliceLen = (endOffset - offset) and 0x7FFFFFFE
            if (sliceLen >= 3200) {
                val chunkPcm = pcm16k.copyOfRange(offset, offset + sliceLen)
                val segStartMs = safeStart + chunkIdx * OrbisChatVideoLimits.ASR_CHUNK_DURATION_MS
                val segEndMs = min(cappedEnd, segStartMs + (sliceLen / 32L))
                val text = runCatching {
                    transcribeCapturedVoice(context, httpClient, asrProvider, chunkPcm)
                }.getOrNull()?.trim().orEmpty()
                if (text.isNotBlank()) {
                    if (pcm16k.size > chunkBytes) {
                        segments += "[${OrbisAttachmentMaterialFormat.formatDurationLabel(segStartMs)}–${OrbisAttachmentMaterialFormat.formatDurationLabel(segEndMs)}] $text"
                    } else {
                        segments += text
                    }
                }
            }
            offset += chunkBytes
            chunkIdx++
        }

        val joined = segments.joinToString("\n").trim()
        require(joined.isNotBlank()) { "未在视频音轨中识别到清晰语音" }
        // Cache ONLY raw transcript body on disk so different selections sharing the same decoded
        // window (e.g. 1–181s vs 1–201s) reuse ASR output while computing the truncation note per request.
        runCatching { cacheFile.writeText(joined) }
        ExtractedVideoSubtitleResult(
            transcript = formatTranscriptWithTruncation(joined),
            asrLabel = asrLabel,
            truncatedByDurationCap = truncated,
        )
    }

    /**
     * Extracts the bounded `[startMs, endMs)` audio track of a local video into a 16kHz mono PCM16
     * WAV inside `filesDir/orbis-audio-analysis-input/` (the managed root accepted by
     * `AudioAnalysisCoordinator`) so video clips reuse the exact same original-audio analysis
     * pipeline, silent-PCM short-circuit, and durable non-double-billing ledger as voice notes.
     */
    suspend fun extractAudioTrackToAnalysisWav(
        context: Context,
        file: File,
        startMs: Long,
        endMs: Long,
    ): ExtractedVideoAudioWav = withContext(Dispatchers.IO) {
        val probe = probeVideoFile(file) ?: error("无法读取视频信息")
        require(probe.hasAudio) { "该视频没有音轨" }

        val resolvedRange = OrbisChatVideoSampling.resolveAudioTranscribeRangeMs(
            probeDurationMs = probe.durationMs,
            requestedStartMs = startMs,
            requestedEndMs = endMs,
        ) ?: error("视频音轨选区无效或超出范围")
        val safeStart = resolvedRange.startMs
        val cappedEnd = resolvedRange.endMs
        val truncated = resolvedRange.truncatedByDurationCap
        val spanMs = (cappedEnd - safeStart).coerceAtLeast(0L)

        val digestKey = MessageDigest.getInstance("SHA-256")
            .digest("${file.name}|${file.length()}|${file.lastModified()}|$safeStart|$cappedEnd".toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val managedDir = File(context.filesDir, "orbis-audio-analysis-input").apply { mkdirs() }
        val targetWav = File(managedDir, "video_${digestKey}_${safeStart}_${cappedEnd}.wav")
        if (targetWav.isFile && targetWav.length() > 44L) {
            return@withContext ExtractedVideoAudioWav(
                wavFile = targetWav,
                durationMs = spanMs,
                truncatedByDurationCap = truncated,
            )
        }

        val pcm16k = decodeAudioTrackToPcm16kMono(file, safeStart, cappedEnd)
        require(pcm16k.size >= 3200) { "视频音轨为空或无法解码声音" }
        val wavBytes = pcm16MonoWav(pcm16k, 16_000)
        require(wavBytes.size <= 12 * 1024 * 1024) { "提取的视频原声超出大小限制" }
        val tmp = File(managedDir, "${targetWav.name}.tmp.${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(wavBytes)
                out.fd.sync()
            }
            if (!tmp.renameTo(targetWav)) {
                tmp.copyTo(targetWav, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        ExtractedVideoAudioWav(
            wavFile = targetWav,
            durationMs = spanMs,
            truncatedByDurationCap = truncated,
        )
    }

    private fun decodeAudioTrackToPcm16kMono(file: File, startMs: Long, endMs: Long): ByteArray {
        if (startMs < 0L || endMs <= startMs) return ByteArray(0)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return ByteArray(0)

            extractor.selectTrack(audioTrackIndex)
            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = endMs.coerceAtLeast(startMs) * 1000L
            if (startUs > 0L) {
                // Seek slightly before startUs using PREVIOUS_SYNC so decoder priming and any
                // straddling codec frame covering startUs are decoded cleanly, then clipped at
                // exact sample boundaries via clipDecodedAudioBlockToRange.
                extractor.seekTo(max(0L, startUs - 50_000L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return ByteArray(0)
            var srcSampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            var srcChannelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val outPcm = ByteArrayOutputStream(256 * 1024)
            val maxOutBytes = ((OrbisChatVideoLimits.MAX_AUDIO_TRANSCRIBE_DURATION_MS / 1000L) * 32_000L).toInt()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var emptyIterations = 0

            while (!outputDone && outPcm.size() < maxOutBytes && emptyIterations < 400) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTime = extractor.sampleTime
                            if (sampleSize < 0 || (endUs > 0L && sampleTime > endUs + 250_000L)) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx >= 0 -> {
                        emptyIterations = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val raw = ByteArray(bufferInfo.size)
                            outBuf.get(raw)
                            val clipped = OrbisChatVideoSampling.clipDecodedAudioBlockToRange(
                                pcm16Le = raw,
                                blockStartUs = bufferInfo.presentationTimeUs,
                                sampleRate = srcSampleRate,
                                channels = srcChannelCount,
                                rangeStartUs = startUs,
                                rangeEndUs = endUs,
                            )
                            if (clipped.isNotEmpty()) {
                                val resampled = downmixAndResampleTo16kMono(clipped, srcSampleRate, srcChannelCount)
                                val remaining = maxOutBytes - outPcm.size()
                                if (remaining > 0) {
                                    val toWrite = min(resampled.size, remaining) and 0x7FFFFFFE
                                    if (toWrite > 0) outPcm.write(resampled, 0, toWrite)
                                }
                            }
                        }
                        val pastEnd = bufferInfo.presentationTimeUs >= endUs
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || pastEnd) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                    }
                    else -> emptyIterations++
                }
            }
            return outPcm.toByteArray()
        } catch (_: Exception) {
            return ByteArray(0)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun downmixAndResampleTo16kMono(pcm16Le: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val frameBytes = channels * 2
        val srcFrames = pcm16Le.size / frameBytes
        if (srcFrames <= 0) return ByteArray(0)
        val mono = ShortArray(srcFrames)
        val bb = java.nio.ByteBuffer.wrap(pcm16Le).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until srcFrames) {
            var acc = 0
            for (c in 0 until channels) {
                acc += bb.getShort(f * frameBytes + c * 2).toInt()
            }
            mono[f] = (acc / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val dstFrames = if (sampleRate == 16000) srcFrames else max(1, (srcFrames.toLong() * 16000L / sampleRate.toLong()).toInt())
        val out = ByteArray(dstFrames * 2)
        for (i in 0 until dstFrames) {
            val sample: Int = if (sampleRate == 16000) {
                mono[i].toInt()
            } else {
                val pos = i.toDouble() * sampleRate.toDouble() / 16000.0
                val a = pos.toInt().coerceIn(0, srcFrames - 1)
                val b = (a + 1).coerceIn(0, srcFrames - 1)
                val frac = pos - a
                (mono[a] + (mono[b] - mono[a]) * frac).roundToInt()
            }
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun retrieveScaledFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        maxEdge: Int,
    ): Bitmap? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching {
                retriever.getScaledFrameAtTime(timeUs, option, maxEdge, maxEdge)
            }.getOrNull()
        } else null
        if (raw != null) return raw

        val full = runCatching { retriever.getFrameAtTime(timeUs, option) }.getOrNull() ?: return null
        val longest = max(full.width, full.height)
        if (longest <= maxEdge) return full
        val scale = maxEdge.toDouble() / longest.toDouble()
        val tw = (full.width * scale).roundToInt().coerceIn(1, maxEdge)
        val th = (full.height * scale).roundToInt().coerceIn(1, maxEdge)
        val scaled = Bitmap.createScaledBitmap(full, tw, th, true)
        if (scaled !== full) full.recycle()
        return scaled
    }

    private fun bitmapLumaSignature16(bitmap: Bitmap): IntArray {
        val sig = IntArray(256)
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        for (sy in 0 until 16) {
            val y = ((sy + 0.5) * h / 16.0).toInt().coerceIn(0, h - 1)
            for (sx in 0 until 16) {
                val x = ((sx + 0.5) * w / 16.0).toInt().coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                sig[sy * 16 + sx] = (r * 77 + g * 150 + b * 29) ushr 8
            }
        }
        return sig
    }

    private fun saveBitmapJpeg(bitmap: Bitmap, outFile: File, quality: Int): Boolean = try {
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos)
        }
        if (tmp.renameTo(outFile)) true else {
            tmp.copyTo(outFile, overwrite = true)
            tmp.delete()
            outFile.isFile && outFile.length() > 0L
        }
    } catch (_: Exception) {
        false
    }

    private fun scanVideoFrameTimestampsMsInRange(file: File, startMs: Long, endMs: Long): List<Long>? =
        scanVideoFrameTimestampsUsInRange(file, startMs, endMs)?.map { it / 1000L }?.distinct()?.sorted()

    /**
     * Scans container video frame PTS values (in exact microseconds) strictly inside `[startMs, endMs]`.
     * Uses linear scan for short spans and segmented anchor seeks for long high-FPS videos (e.g.
     * 60fps 10-minute clips) so tail frames are never truncated by a fixed linear sample cap.
     */
    private fun scanVideoFrameTimestampsUsInRange(
        file: File,
        startMs: Long,
        endMs: Long,
        anchorTimestampsMs: List<Long> = emptyList(),
    ): List<Long>? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/", ignoreCase = true)) {
                    videoTrack = i
                    break
                }
            }
            if (videoTrack < 0) return null
            extractor.selectTrack(videoTrack)
            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = max(startMs, endMs).coerceAtLeast(0L) * 1000L
            val ptsSet = linkedSetOf<Long>()

            fun scanWindow(windowStartUs: Long, windowEndUs: Long, maxSamples: Int): Boolean {
                val seekTargetUs = max(0L, windowStartUs - 2_000_000L)
                extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var scanned = 0
                while (scanned < maxSamples) {
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleTimeUs < 0L) return true
                    if (sampleTimeUs in startUs..endUs) {
                        ptsSet += sampleTimeUs
                    }
                    if (sampleTimeUs > windowEndUs + 2_000_000L || sampleTimeUs > endUs + 2_000_000L) {
                        return true
                    }
                    if (!extractor.advance()) return true
                    scanned++
                }
                return false
            }

            val spanUs = endUs - startUs
            val completedLinear = if (spanUs <= 60_000_000L) {
                scanWindow(startUs, endUs, 12_000)
            } else {
                false
            }
            if (!completedLinear) {
                val anchorsUs = linkedSetOf<Long>()
                anchorsUs += startUs
                anchorTimestampsMs.forEach { tsMs ->
                    val tsUs = tsMs.coerceAtLeast(0L) * 1000L
                    if (tsUs in startUs..endUs) anchorsUs += tsUs
                }
                if (anchorTimestampsMs.isEmpty() && spanUs > 0L) {
                    val segments = 24
                    for (i in 1 until segments) {
                        anchorsUs += startUs + (spanUs * i) / segments
                    }
                }
                anchorsUs += endUs
                for (anchorUs in anchorsUs.sorted()) {
                    val winStart = max(startUs, anchorUs - 2_000_000L)
                    val winEnd = min(endUs, anchorUs + 2_000_000L)
                    // 4,500 samples covers up to a 75s GOP at 60fps (pure demuxer header read, zero decode).
                    scanWindow(winStart, winEnd, 4_500)
                }
            }
            ptsSet.sorted()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun cacheSubdir(context: Context, file: File, tag: String): File {
        val root = File(context.cacheDir, OrbisChatVideoLimits.CACHE_DIR_NAME).apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - OrbisChatVideoLimits.CACHE_TTL_MS
        root.listFiles()?.forEach { child ->
            if (child.lastModified() < cutoff) runCatching { child.deleteRecursively() }
        }
        val key = sha256Hex("${file.canonicalPath}|${file.length()}|${file.lastModified()}|$tag|v4").take(28)
        return File(root, key).apply { mkdirs() }
    }

    private fun readCachedManifest(dir: File, manifest: File): List<ExtractedVideoKeyFrame>? {
        val lines = runCatching { manifest.readLines() }.getOrNull().orEmpty().filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val list = mutableListOf<ExtractedVideoKeyFrame>()
        for (line in lines) {
            val sep = line.indexOf('|')
            if (sep <= 0) return null
            val ts = line.substring(0, sep).toLongOrNull() ?: return null
            val name = line.substring(sep + 1)
            val file = File(dir, name)
            if (!file.isFile || file.length() <= 0L) return null
            list += ExtractedVideoKeyFrame(ts, file.toCanonicalFileUriString())
        }
        return list.takeIf { it.isNotEmpty() }
    }

    private fun writeCachedManifest(manifest: File, frames: List<ExtractedVideoKeyFrame>) {
        runCatching {
            val content = frames.joinToString("\n") { frame ->
                val name = File(java.net.URI(frame.fileUrl)).name
                "${frame.timestampMs}|$name"
            }
            manifest.writeText(content)
        }
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
