package me.rerere.rikkahub.data.orbis.gif

import me.rerere.rikkahub.data.orbis.OrbisStickerImages
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object OrbisGifLimits {
    const val MAX_DECODE_BYTES = 12 * 1024 * 1024
    const val MAX_CANVAS_DIM = 4096
    const val MAX_DECODE_PIXELS = 2048 * 2048
    const val MAX_DECODE_FRAMES = 240
    const val MAX_MARKET_GIF_FRAMES = 300
    const val MAX_SCAN_FRAMES = 2000
    const val DEFAULT_VISION_KEYFRAMES = 5
    const val MAX_KEYFRAME_EDGE_PX = 512
    const val MAX_KEYFRAME_POOL_BYTES = 16 * 1024 * 1024
}

internal data class FullSpanGifKeyFrames(
    val width: Int,
    val height: Int,
    val totalFrameCount: Int,
    val totalDurationMs: Int,
    val keyframes: List<SelectedGifKeyFrame>,
)

internal data class GifProbeInfo(
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val totalDurationMs: Int,
    val isAnimated: Boolean,
)

internal data class DecodedGifFrame(
    val index: Int,
    val timestampMs: Int,
    val delayMs: Int,
    val pixels: IntArray, // ARGB 0xAARRGGBB, length = width * height
)

internal data class DecodedGif(
    val width: Int,
    val height: Int,
    val totalDurationMs: Int,
    val frames: List<DecodedGifFrame>,
) {
    val isAnimated: Boolean get() = frames.size > 1
}

internal data class SelectedGifKeyFrame(
    val frameIndex: Int,
    val timestampMs: Int,
    val delayMs: Int,
    val pixels: IntArray,
)

internal data class CompressedGifResult(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val totalDurationMs: Int,
    val wasCompressed: Boolean,
)

internal class GifTooLargeException(message: String) : IllegalArgumentException(message)

/**
 * Pure-JVM GIF87a/GIF89a parser, compositor, motion/caption keyframe selector, and LZW encoder.
 * Zero Android dependencies so every decoding, keyframe-selection, and compression invariant
 * runs directly in JVM unit tests and identically on Android devices.
 */
internal object OrbisGifCodec {

    fun isGifHeader(bytes: ByteArray): Boolean =
        bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()

    /**
     * Lightweight structure probe: inspects dimensions, frame count, and duration without LZW
     * pixel decompression. Returns null for non-GIF or malformed streams.
     */
    fun probe(rawBytes: ByteArray): GifProbeInfo? {
        if (!isGifHeader(rawBytes) || rawBytes.size < 14 || rawBytes.size > OrbisGifLimits.MAX_DECODE_BYTES) {
            return null
        }
        val width = readU16LE(rawBytes, 6)
        val height = readU16LE(rawBytes, 8)
        if (width !in 1..OrbisGifLimits.MAX_CANVAS_DIM || height !in 1..OrbisGifLimits.MAX_CANVAS_DIM) {
            return null
        }
        val packed = rawBytes[10].toInt() and 0xFF
        var pos = 13
        if ((packed and 0x80) != 0) {
            val gctEntries = 1 shl ((packed and 0x07) + 1)
            pos += gctEntries * 3
            if (pos > rawBytes.size) return null
        }

        var frameCount = 0
        var totalDurationMs = 0
        var pendingDelayMs = 100

        while (pos < rawBytes.size) {
            val block = rawBytes[pos++].toInt() and 0xFF
            when (block) {
                0x3B -> break // Trailer
                0x21 -> { // Extension
                    if (pos >= rawBytes.size) return null
                    val label = rawBytes[pos++].toInt() and 0xFF
                    if (label == 0xF9) {
                        if (pos + 5 > rawBytes.size) return null
                        val blockSize = rawBytes[pos++].toInt() and 0xFF
                        if (blockSize != 4) {
                            pos = skipSubBlocks(rawBytes, pos - 1) ?: return null
                        } else {
                            // packed = rawBytes[pos], delay = rawBytes[pos+1..pos+2], trans = rawBytes[pos+3]
                            val delayCs = readU16LE(rawBytes, pos + 1)
                            pendingDelayMs = normalizeDelayCs(delayCs)
                            pos += 4
                            if (pos >= rawBytes.size || rawBytes[pos].toInt() != 0) return null
                            pos++ // terminator
                        }
                    } else {
                        pos = skipSubBlocks(rawBytes, pos) ?: return null
                    }
                }
                0x2C -> { // Image Descriptor
                    if (pos + 9 > rawBytes.size) return null
                    val imgW = readU16LE(rawBytes, pos + 4)
                    val imgH = readU16LE(rawBytes, pos + 6)
                    val imgPacked = rawBytes[pos + 8].toInt() and 0xFF
                    pos += 9
                    if (imgW <= 0 || imgH <= 0) return null
                    if ((imgPacked and 0x80) != 0) {
                        val lctEntries = 1 shl ((imgPacked and 0x07) + 1)
                        pos += lctEntries * 3
                        if (pos > rawBytes.size) return null
                    }
                    if (pos >= rawBytes.size) return null
                    val minCodeSize = rawBytes[pos++].toInt() and 0xFF
                    if (minCodeSize !in 2..11) return null
                    pos = skipSubBlocks(rawBytes, pos) ?: return null
                    frameCount++
                    totalDurationMs += pendingDelayMs
                    pendingDelayMs = 100
                    if (frameCount > 2000) return null
                }
                0x00 -> continue // Stray zero byte tolerance seen in some encoders
                else -> return null
            }
        }
        if (frameCount <= 0) return null
        return GifProbeInfo(
            width = width,
            height = height,
            frameCount = frameCount,
            totalDurationMs = totalDurationMs,
            isAnimated = frameCount > 1,
        )
    }

    private data class GifStreamSummary(
        val width: Int,
        val height: Int,
        val totalFrameCount: Int,
        val totalDurationMs: Int,
    )

    /**
     * Streams every frame of a GIF (up to [maxScanFrames]) using a single reusable ARGB canvas,
     * faithfully applying GIF89a disposal methods 0/1/2/3 across the full duration without OOM.
     */
    private fun streamFrames(
        rawBytes: ByteArray,
        maxScanFrames: Int = OrbisGifLimits.MAX_SCAN_FRAMES,
        onFrame: (frameIndex: Int, timestampMs: Int, delayMs: Int, canvas: IntArray, width: Int, height: Int) -> Unit,
    ): GifStreamSummary {
        require(isGifHeader(rawBytes) && rawBytes.size >= 14) { "无效的 GIF 文件头" }
        require(rawBytes.size <= OrbisGifLimits.MAX_DECODE_BYTES) { "GIF 文件体积超过解码上限" }

        val width = readU16LE(rawBytes, 6)
        val height = readU16LE(rawBytes, 8)
        require(width in 1..OrbisGifLimits.MAX_CANVAS_DIM && height in 1..OrbisGifLimits.MAX_CANVAS_DIM) {
            "GIF 画布尺寸无效"
        }
        require(width.toLong() * height.toLong() <= OrbisGifLimits.MAX_DECODE_PIXELS.toLong()) {
            "GIF 画布像素数过大"
        }

        val packed = rawBytes[10].toInt() and 0xFF
        var pos = 13
        val gct: IntArray? = if ((packed and 0x80) != 0) {
            val entries = 1 shl ((packed and 0x07) + 1)
            require(pos + entries * 3 <= rawBytes.size) { "GIF 全局色表截断" }
            readColorTable(rawBytes, pos, entries).also { pos += entries * 3 }
        } else null

        val canvas = IntArray(width * height)
        var frameCount = 0
        var elapsedMs = 0

        var gceDisposal = 0
        var gceHasTrans = false
        var gceTransIndex = 0
        var gceDelayMs = 100

        while (pos < rawBytes.size && frameCount < maxScanFrames) {
            val block = rawBytes[pos++].toInt() and 0xFF
            when (block) {
                0x3B -> break
                0x21 -> {
                    if (pos >= rawBytes.size) break
                    val label = rawBytes[pos++].toInt() and 0xFF
                    if (label == 0xF9 && pos + 5 <= rawBytes.size && (rawBytes[pos].toInt() and 0xFF) == 4) {
                        val gcePacked = rawBytes[pos + 1].toInt() and 0xFF
                        gceDisposal = (gcePacked ushr 2) and 0x07
                        gceHasTrans = (gcePacked and 0x01) != 0
                        gceDelayMs = normalizeDelayCs(readU16LE(rawBytes, pos + 2))
                        gceTransIndex = rawBytes[pos + 4].toInt() and 0xFF
                        pos += 6
                    } else {
                        pos = skipSubBlocks(rawBytes, pos) ?: break
                    }
                }
                0x2C -> {
                    require(pos + 9 <= rawBytes.size) { "GIF 帧头截断" }
                    val left = readU16LE(rawBytes, pos)
                    val top = readU16LE(rawBytes, pos + 2)
                    val imgW = readU16LE(rawBytes, pos + 4)
                    val imgH = readU16LE(rawBytes, pos + 6)
                    val imgPacked = rawBytes[pos + 8].toInt() and 0xFF
                    pos += 9

                    val hasLct = (imgPacked and 0x80) != 0
                    val interlaced = (imgPacked and 0x40) != 0
                    val colorTable = if (hasLct) {
                        val entries = 1 shl ((imgPacked and 0x07) + 1)
                        require(pos + entries * 3 <= rawBytes.size) { "GIF 局部色表截断" }
                        readColorTable(rawBytes, pos, entries).also { pos += entries * 3 }
                    } else {
                        gct ?: IntArray(256) { 0xFF000000.toInt() }
                    }

                    require(pos < rawBytes.size) { "GIF LZW 缺少最小位宽" }
                    val minCodeSize = rawBytes[pos++].toInt() and 0xFF
                    require(minCodeSize in 2..11) { "GIF LZW 位宽无效" }

                    val lzwStream = ByteArrayOutputStream()
                    while (pos < rawBytes.size) {
                        val subLen = rawBytes[pos++].toInt() and 0xFF
                        if (subLen == 0) break
                        require(pos + subLen <= rawBytes.size) { "GIF 像素子块截断" }
                        lzwStream.write(rawBytes, pos, subLen)
                        pos += subLen
                    }

                    val expectedPixels = (imgW.toLong() * imgH.toLong()).coerceAtMost(OrbisGifLimits.MAX_DECODE_PIXELS.toLong()).toInt()
                    val indices = lzwDecode(lzwStream.toByteArray(), minCodeSize, expectedPixels)

                    val savedBeforeFrame = if (gceDisposal == 3) canvas.copyOf() else null

                    if (imgW > 0 && imgH > 0) {
                        var srcRow = 0
                        if (!interlaced) {
                            for (y in 0 until imgH) {
                                val dstY = top + y
                                if (dstY in 0 until height) {
                                    val dstRowOffset = dstY * width
                                    val srcRowOffset = y * imgW
                                    for (x in 0 until imgW) {
                                        val dstX = left + x
                                        if (dstX !in 0 until width) continue
                                        val idx = indices[srcRowOffset + x].toInt() and 0xFF
                                        if (gceHasTrans && idx == gceTransIndex) continue
                                        if (idx < colorTable.size) {
                                            canvas[dstRowOffset + dstX] = colorTable[idx]
                                        }
                                    }
                                }
                            }
                        } else {
                            val passStarts = intArrayOf(0, 4, 2, 1)
                            val passSteps = intArrayOf(8, 8, 4, 2)
                            for (p in 0 until 4) {
                                var y = passStarts[p]
                                while (y < imgH) {
                                    val dstY = top + y
                                    val srcRowOffset = srcRow * imgW
                                    if (dstY in 0 until height && srcRowOffset + imgW <= indices.size) {
                                        val dstRowOffset = dstY * width
                                        for (x in 0 until imgW) {
                                            val dstX = left + x
                                            if (dstX !in 0 until width) continue
                                            val idx = indices[srcRowOffset + x].toInt() and 0xFF
                                            if (gceHasTrans && idx == gceTransIndex) continue
                                            if (idx < colorTable.size) {
                                                canvas[dstRowOffset + dstX] = colorTable[idx]
                                            }
                                        }
                                    }
                                    srcRow++
                                    y += passSteps[p]
                                }
                            }
                        }
                    }

                    onFrame(frameCount, elapsedMs, gceDelayMs, canvas, width, height)
                    frameCount++
                    elapsedMs += gceDelayMs

                    when (gceDisposal) {
                        2 -> {
                            val x0 = max(0, left)
                            val y0 = max(0, top)
                            val x1 = min(width, left + imgW)
                            val y1 = min(height, top + imgH)
                            for (y in y0 until y1) {
                                val rowOff = y * width
                                for (x in x0 until x1) {
                                    canvas[rowOff + x] = 0x00000000
                                }
                            }
                        }
                        3 -> {
                            if (savedBeforeFrame != null) {
                                savedBeforeFrame.copyInto(canvas)
                            }
                        }
                    }

                    gceDisposal = 0
                    gceHasTrans = false
                    gceTransIndex = 0
                    gceDelayMs = 100
                }
                0x00 -> continue
                else -> break
            }
        }

        require(frameCount > 0) { "GIF 不包含任何有效画面帧" }
        return GifStreamSummary(width, height, frameCount, elapsedMs)
    }

    /**
     * Decodes a GIF stream into full-canvas composited ARGB frames honoring GIF89a disposal
     * methods (0, 1, 2, 3), local/global color tables, transparency, and interlacing.
     */
    fun decode(rawBytes: ByteArray, maxFrames: Int = OrbisGifLimits.MAX_DECODE_FRAMES): DecodedGif {
        val frames = mutableListOf<DecodedGifFrame>()
        val summary = streamFrames(rawBytes, maxScanFrames = maxFrames) { idx, ts, delay, canvas, _, _ ->
            frames += DecodedGifFrame(idx, ts, delay, canvas.copyOf())
        }
        return DecodedGif(
            width = summary.width,
            height = summary.height,
            totalDurationMs = summary.totalDurationMs,
            frames = frames,
        )
    }

    /**
     * Full-span streaming keyframe extractor for vision models:
     * scans EVERY frame across the entire GIF (up to 2,000 frames) with bounded memory,
     * preserving true frame count, true total duration, opening frame, true tail frame, and
     * localized caption/motion peaks even when text only appears at the very end of a 300-frame GIF.
     */
    fun decodeKeyFrames(
        rawBytes: ByteArray,
        maxKeyFrames: Int = OrbisGifLimits.DEFAULT_VISION_KEYFRAMES,
    ): FullSpanGifKeyFrames = decodeKeyFrames(
        rawBytes = rawBytes,
        maxKeyFrames = maxKeyFrames,
        maxFrameEdgePx = OrbisGifLimits.MAX_KEYFRAME_EDGE_PX,
    )

    fun decodeKeyFrames(
        rawBytes: ByteArray,
        maxKeyFrames: Int,
        maxFrameEdgePx: Int,
    ): FullSpanGifKeyFrames {
        data class Candidate(
            val frame: DecodedGifFrame,
            val sig: IntArray,
        )

        var firstCandidate: Candidate? = null
        var tailCandidate: Candidate? = null
        val intermediate = mutableListOf<Candidate>()
        var lastSig: IntArray? = null
        var outWidth = 0
        var outHeight = 0
        var maxIntermediatePool = 32

        fun captureCanvasPixels(canvas: IntArray, w: Int, h: Int): IntArray {
            if (outWidth <= 0 || outHeight <= 0) {
                val longest = max(w, h)
                if (maxFrameEdgePx > 0 && longest > maxFrameEdgePx) {
                    val (tw, th) = scaledDimensions(w, h, maxFrameEdgePx)
                    outWidth = tw
                    outHeight = th
                } else {
                    outWidth = w
                    outHeight = h
                }
                val bytesPerFrame = max(1L, outWidth.toLong() * outHeight.toLong() * 4L)
                maxIntermediatePool = (OrbisGifLimits.MAX_KEYFRAME_POOL_BYTES.toLong() / bytesPerFrame)
                    .toInt()
                    .coerceIn(12, 32)
            }
            return if (outWidth == w && outHeight == h) {
                canvas.copyOf()
            } else {
                scalePixelsNearestOrBilinear(canvas, w, h, outWidth, outHeight)
            }
        }

        val summary = streamFrames(rawBytes, maxScanFrames = OrbisGifLimits.MAX_SCAN_FRAMES) { idx, ts, delay, canvas, w, h ->
            val sig = buildLumaSignature(canvas, w, h, 16)
            val prevSig = lastSig
            val diffFromPrev = if (prevSig == null) Double.MAX_VALUE else visualDistance(prevSig, sig)

            if (idx == 0) {
                firstCandidate = Candidate(DecodedGifFrame(idx, ts, delay, captureCanvasPixels(canvas, w, h)), sig)
                lastSig = sig
            } else {
                // Always keep the latest frame as the true tail frame (only 1 buffer retained)
                val cand = Candidate(DecodedGifFrame(idx, ts, delay, captureCanvasPixels(canvas, w, h)), sig)
                tailCandidate = cand
                if (diffFromPrev >= 2.5 || idx % 16 == 0) {
                    intermediate += cand
                    lastSig = sig
                    if (intermediate.size > maxIntermediatePool) {
                        // Evict the intermediate candidate with the lowest combined global+local
                        // uniqueness. Never compare the newest candidate against itself!
                        val firstSig = firstCandidate!!.sig
                        var dropIdx = 0
                        var minScore = Double.MAX_VALUE
                        for (i in intermediate.indices) {
                            val curSig = intermediate[i].sig
                            val leftSig = if (i == 0) firstSig else intermediate[i - 1].sig
                            val localNovelty = if (i < intermediate.lastIndex) {
                                min(
                                    visualDistance(curSig, leftSig),
                                    visualDistance(curSig, intermediate[i + 1].sig),
                                )
                            } else {
                                visualDistance(curSig, leftSig)
                            }
                            var globalMinDist = visualDistance(curSig, firstSig)
                            for (j in intermediate.indices) {
                                if (j == i) continue
                                val d = visualDistance(curSig, intermediate[j].sig)
                                if (d < globalMinDist) {
                                    globalMinDist = d
                                    if (globalMinDist == 0.0) break
                                }
                            }
                            val score = 0.7 * globalMinDist + 0.3 * localNovelty
                            if (score < minScore) {
                                minScore = score
                                dropIdx = i
                            }
                        }
                        intermediate.removeAt(dropIdx)
                    }
                }
            }
        }

        val combined = buildList {
            firstCandidate?.let { add(it.frame) }
            intermediate.forEach { if (it.frame.index != firstCandidate?.frame?.index) add(it.frame) }
            tailCandidate?.let { tail ->
                if (none { it.index == tail.frame.index }) add(tail.frame)
            }
        }.sortedBy { it.index }

        val effectiveW = if (outWidth > 0) outWidth else summary.width
        val effectiveH = if (outHeight > 0) outHeight else summary.height
        val decodedPool = DecodedGif(
            width = effectiveW,
            height = effectiveH,
            totalDurationMs = summary.totalDurationMs,
            frames = combined,
        )
        val picked = selectKeyFrames(decodedPool, maxFrames = maxKeyFrames)
        return FullSpanGifKeyFrames(
            width = effectiveW,
            height = effectiveH,
            totalFrameCount = summary.totalFrameCount,
            totalDurationMs = summary.totalDurationMs,
            keyframes = picked,
        )
    }

    /**
     * Picks up to [maxFrames] key frames in strict chronological playback order, balancing global
     * motion changes and localized high-contrast changes (blinks, gestures, flashing meme text).
     * Strictly honors `maxFrames` budget (including `maxFrames = 1`), and when `maxFrames >= 2`
     * always pins BOTH opening frame `0` and true tail frame `frames.lastIndex`.
     */
    fun selectKeyFrames(
        decoded: DecodedGif,
        maxFrames: Int = OrbisGifLimits.DEFAULT_VISION_KEYFRAMES,
    ): List<SelectedGifKeyFrame> {
        val frames = decoded.frames
        if (frames.isEmpty()) return emptyList()
        val limit = maxFrames.coerceIn(1, 8)
        if (frames.size <= limit) {
            return frames.map { SelectedGifKeyFrame(it.index, it.timestampMs, it.delayMs, it.pixels) }
        }
        if (limit == 1) {
            val f = frames.first()
            return listOf(SelectedGifKeyFrame(f.index, f.timestampMs, f.delayMs, f.pixels))
        }

        // Compute compact 32x32 luma signatures for fast visual distance comparison
        val sigSize = 32
        val sigs = frames.map { frame -> buildLumaSignature(frame.pixels, decoded.width, decoded.height, sigSize) }

        val selected = linkedSetOf<Int>()
        selected += 0 // Always keep opening frame
        selected += frames.lastIndex // Always pin true closing/tail frame when limit >= 2

        // Greedily pick frames that maximize minimum distance to already-selected frames
        while (selected.size < limit) {
            var bestIdx = -1
            var bestScore = -1.0
            for (i in frames.indices) {
                if (i in selected) continue
                var minDist = Double.MAX_VALUE
                for (s in selected) {
                    val d = visualDistance(sigs[i], sigs[s])
                    if (d < minDist) minDist = d
                }
                // Slight tie-breaker favoring wider temporal spread when visual distances tie
                val minTimeGap = selected.minOf { abs(frames[i].timestampMs - frames[it].timestampMs) }
                val score = minDist + minTimeGap * 0.0002
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            selected += bestIdx
        }

        return selected.sorted().map { idx ->
            val f = frames[idx]
            SelectedGifKeyFrame(f.index, f.timestampMs, f.delayMs, f.pixels)
        }
    }

    /**
     * Compresses an animated (or single-frame) GIF into a strict valid GIF89a fitting within
     * [maxBytes], [maxEdge], and [maxFrames] while spanning the full original duration and
     * preserving the true opening and closing frames.
     */
    fun compressAnimatedGif(
        rawBytes: ByteArray,
        maxBytes: Int,
        maxEdge: Int = 320,
        maxFrames: Int = OrbisGifLimits.MAX_MARKET_GIF_FRAMES,
    ): CompressedGifResult {
        require(isGifHeader(rawBytes)) { "不是有效的 GIF 图片" }
        val trimmed = OrbisStickerImages.stripTrailingContainerData(rawBytes)
        val probed = probe(trimmed) ?: throw IllegalArgumentException("无法解析 GIF 动图结构，可能已损坏")

        // Fast path: already fits size, dimension, AND frame-count limits cleanly with valid trailer
        if (trimmed.size <= maxBytes &&
            probed.width <= maxEdge &&
            probed.height <= maxEdge &&
            probed.frameCount <= maxFrames &&
            trimmed.isNotEmpty() &&
            trimmed.last() == 0x3B.toByte()
        ) {
            return CompressedGifResult(
                bytes = trimmed,
                width = probed.width,
                height = probed.height,
                frameCount = probed.frameCount,
                totalDurationMs = probed.totalDurationMs,
                wasCompressed = false,
            )
        }

        // Single-pass full-span streaming decode: preserves opening frame, true tail frame, and exact total duration.
        // Downscales each retained frame immediately to <= maxEdge so high-resolution GIFs (e.g. 2048x2048)
        // never accumulate gigabytes of full-canvas ARGB buffers before the compression ladder runs.
        val decodeCap = min(64, maxFrames.coerceAtLeast(1))
        val keepIndices = selectSpanIndicesPreservingTail(probed.frameCount, decodeCap).toSet()
        val sampledFrames = mutableListOf<DecodedGifFrame>()
        var pendingSkippedDelay = 0
        var workW = 0
        var workH = 0
        val summary = streamFrames(trimmed, maxScanFrames = OrbisGifLimits.MAX_SCAN_FRAMES) { idx, ts, delay, canvas, w, h ->
            if (idx in keepIndices) {
                if (workW <= 0 || workH <= 0) {
                    val longest = max(w, h)
                    if (maxEdge > 0 && longest > maxEdge) {
                        val (tw, th) = scaledDimensions(w, h, maxEdge)
                        workW = tw
                        workH = th
                    } else {
                        workW = w
                        workH = h
                    }
                }
                if (pendingSkippedDelay > 0 && sampledFrames.isNotEmpty()) {
                    val last = sampledFrames.removeAt(sampledFrames.lastIndex)
                    sampledFrames += last.copy(delayMs = last.delayMs + pendingSkippedDelay)
                    pendingSkippedDelay = 0
                }
                val framePixels = if (workW == w && workH == h) {
                    canvas.copyOf()
                } else {
                    scalePixelsNearestOrBilinear(canvas, w, h, workW, workH)
                }
                sampledFrames += DecodedGifFrame(idx, ts, delay, framePixels)
            } else {
                pendingSkippedDelay += delay
            }
        }
        if (pendingSkippedDelay > 0 && sampledFrames.isNotEmpty()) {
            val last = sampledFrames.removeAt(sampledFrames.lastIndex)
            sampledFrames += last.copy(delayMs = last.delayMs + pendingSkippedDelay)
        }
        val decoded = DecodedGif(
            width = if (workW > 0) workW else summary.width,
            height = if (workH > 0) workH else summary.height,
            totalDurationMs = summary.totalDurationMs,
            frames = sampledFrames,
        )

        val origMaxEdge = max(decoded.width, decoded.height)
        val edgeLadder = listOf(min(origMaxEdge, maxEdge), 256, 200, 160, 128, 96, 80)
            .filter { it in 32..maxEdge }
            .distinct()
            .sortedDescending()
            .ifEmpty { listOf(min(origMaxEdge, maxEdge).coerceAtLeast(32)) }

        val frameCaps = if (decoded.frames.size <= 1) {
            listOf(1)
        } else {
            listOf(min(64, maxFrames), min(48, maxFrames), 30, 20, 14, 10, 8, 6)
                .map { min(it, decoded.frames.size).coerceAtLeast(2) }
                .distinct()
        }
        val colorLadder = listOf(128, 64, 32, 16)

        var smallestBytes: ByteArray? = null
        var smallestW = 0
        var smallestH = 0
        var smallestFrames = 0

        for (targetEdge in edgeLadder) {
            val (tw, th) = scaledDimensions(decoded.width, decoded.height, targetEdge)
            for (maxFrameCount in frameCaps) {
                val sampled = subsampleFrames(decoded.frames, maxFrameCount)
                val scaledFrames = sampled.map { frame ->
                    ScaledFrame(
                        delayMs = frame.delayMs,
                        pixels = if (tw == decoded.width && th == decoded.height) {
                            frame.pixels
                        } else {
                            scalePixelsNearestOrBilinear(frame.pixels, decoded.width, decoded.height, tw, th)
                        },
                    )
                }
                for (maxColors in colorLadder) {
                    val encoded = encodeGif(tw, th, scaledFrames, maxColors)
                    if (smallestBytes == null || encoded.size < smallestBytes.size) {
                        smallestBytes = encoded
                        smallestW = tw
                        smallestH = th
                        smallestFrames = scaledFrames.size
                    }
                    if (encoded.size <= maxBytes && scaledFrames.size <= maxFrames) {
                        return CompressedGifResult(
                            bytes = encoded,
                            width = tw,
                            height = th,
                            frameCount = scaledFrames.size,
                            totalDurationMs = scaledFrames.sumOf { it.delayMs },
                            wasCompressed = true,
                        )
                    }
                }
            }
        }

        val limitKb = maxBytes / 1024
        val bestKb = (smallestBytes?.size ?: trimmed.size) / 1024
        throw GifTooLargeException(
            "GIF 动图超过市场大小限制（最大不得超过 ${limitKb} KB、≤${maxEdge}×${maxEdge}、最多 ${maxFrames} 帧；压缩后仍有约 ${bestKb} KB，${smallestW}×${smallestH} / ${smallestFrames} 帧），请裁剪时长、减少帧数或换一张更轻量的动图。"
        )
    }

    internal fun selectSpanIndicesPreservingTail(totalCount: Int, targetCount: Int): List<Int> {
        if (totalCount <= 0) return emptyList()
        val limit = targetCount.coerceAtLeast(1)
        if (totalCount <= limit) return (0 until totalCount).toList()
        if (limit == 1) return listOf(0)
        val out = linkedSetOf<Int>()
        for (i in 0 until limit) {
            val idx = if (i == limit - 1) totalCount - 1
            else (i.toDouble() * (totalCount - 1).toDouble() / (limit - 1).toDouble()).roundToInt()
                .coerceIn(0, totalCount - 1)
            out += idx
        }
        return out.sorted()
    }

    internal data class ScaledFrame(
        val delayMs: Int,
        val pixels: IntArray,
    )

    /**
     * Pure-Kotlin GIF89a encoder with shared adaptive palette quantization, optional index-0
     * transparency, dirty-rectangle delta optimization, and standard variable-width LZW.
     */
    internal fun encodeGif(
        width: Int,
        height: Int,
        frames: List<ScaledFrame>,
        maxColors: Int = 128,
    ): ByteArray {
        require(width in 1..4096 && height in 1..4096) { "Invalid GIF output dimensions" }
        require(frames.isNotEmpty()) { "GIF must contain at least one frame" }

        val hasTransparency = frames.any { frame ->
            frame.pixels.any { ((it ushr 24) and 0xFF) < 128 }
        }
        // Always reserve index 0 as transparent when multi-frame (enables delta transparency compression!)
        val useTransparentIndex = hasTransparency || frames.size > 1
        val colorBudget = (maxColors.coerceIn(4, 256) - if (useTransparentIndex) 1 else 0).coerceAtLeast(2)

        val paletteRgb = buildMedianCutPalette(frames, colorBudget)
        val totalSlotsNeeded = paletteRgb.size + if (useTransparentIndex) 1 else 0
        var colorTableBits = 1
        while ((1 shl colorTableBits) < totalSlotsNeeded && colorTableBits < 8) {
            colorTableBits++
        }
        val colorTableSize = 1 shl colorTableBits
        val gctRgb = IntArray(colorTableSize)
        val paletteOffset = if (useTransparentIndex) 1 else 0
        for (i in paletteRgb.indices) {
            if (paletteOffset + i < colorTableSize) {
                gctRgb[paletteOffset + i] = paletteRgb[i]
            }
        }

        // Fast 15-bit RGB (5-5-5) lookup cache -> nearest palette index
        val lut = ByteArray(32768) { (-1).toByte() }
        fun nearestIndex(argb: Int): Int {
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < 128 && useTransparentIndex) return 0
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val key = ((r ushr 3) shl 10) or ((g ushr 3) shl 5) or (b ushr 3)
            val cached = lut[key].toInt() and 0xFF
            if (lut[key] != (-1).toByte()) return cached

            var bestIdx = paletteOffset
            var bestDist = Int.MAX_VALUE
            val end = paletteOffset + paletteRgb.size
            for (i in paletteOffset until end) {
                val prgb = gctRgb[i]
                val dr = r - ((prgb ushr 16) and 0xFF)
                val dg = g - ((prgb ushr 8) and 0xFF)
                val db = b - (prgb and 0xFF)
                val dist = dr * dr * 2 + dg * dg * 4 + db * db
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                    if (dist == 0) break
                }
            }
            lut[key] = bestIdx.toByte()
            return bestIdx
        }

        val out = ByteArrayOutputStream(max(4096, width * height))
        // Header
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical Screen Descriptor
        writeU16LE(out, width)
        writeU16LE(out, height)
        val packedGct = 0x80 or ((colorTableBits - 1) shl 4) or (colorTableBits - 1)
        out.write(packedGct)
        out.write(0) // bg color index
        out.write(0) // pixel aspect ratio
        // Global Color Table
        for (i in 0 until colorTableSize) {
            val rgb = gctRgb[i]
            out.write((rgb ushr 16) and 0xFF)
            out.write((rgb ushr 8) and 0xFF)
            out.write(rgb and 0xFF)
        }

        // NETSCAPE2.0 infinite loop extension when animated
        if (frames.size > 1) {
            out.write(0x21)
            out.write(0xFF)
            out.write(11)
            out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
            out.write(3)
            out.write(1)
            writeU16LE(out, 0) // loop forever
            out.write(0)
        }

        val minCodeSize = max(2, colorTableBits)
        var prevIndexed: ByteArray? = null

        for (frameIndex in frames.indices) {
            val frame = frames[frameIndex]
            val indexed = ByteArray(width * height) { i -> nearestIndex(frame.pixels[i]).toByte() }

            var left = 0
            var top = 0
            var boxW = width
            var boxH = height
            var disposal = if (hasTransparency) 2 else 1
            var useDelta = false

            val prev = prevIndexed
            if (prev != null && !hasTransparency && useTransparentIndex) {
                var minX = width
                var minY = height
                var maxX = -1
                var maxY = -1
                for (y in 0 until height) {
                    val rowOff = y * width
                    for (x in 0 until width) {
                        if (indexed[rowOff + x] != prev[rowOff + x]) {
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                        }
                    }
                }
                if (maxX < minX) {
                    // Identical frame: emit 1x1 transparent patch
                    left = 0; top = 0; boxW = 1; boxH = 1
                    disposal = 1
                    useDelta = true
                } else {
                    left = minX; top = minY
                    boxW = maxX - minX + 1; boxH = maxY - minY + 1
                    disposal = 1
                    useDelta = true
                }
            }

            val patch = ByteArray(boxW * boxH)
            if (useDelta && prev != null) {
                for (y in 0 until boxH) {
                    val srcRow = (top + y) * width + left
                    val dstRow = y * boxW
                    for (x in 0 until boxW) {
                        val cur = indexed[srcRow + x]
                        patch[dstRow + x] = if (cur == prev[srcRow + x]) 0 else cur
                    }
                }
            } else {
                indexed.copyInto(patch)
            }

            // Graphic Control Extension
            val delayCs = (frame.delayMs / 10).coerceIn(2, 65535)
            val gcePacked = (disposal shl 2) or (if (useTransparentIndex) 0x01 else 0x00)
            out.write(0x21)
            out.write(0xF9)
            out.write(4)
            out.write(gcePacked)
            writeU16LE(out, delayCs)
            out.write(0) // transparent index 0
            out.write(0)

            // Image Descriptor
            out.write(0x2C)
            writeU16LE(out, left)
            writeU16LE(out, top)
            writeU16LE(out, boxW)
            writeU16LE(out, boxH)
            out.write(0) // no LCT, not interlaced

            // Image Data (LZW)
            out.write(minCodeSize)
            lzwEncode(patch, minCodeSize, out)
            out.write(0) // block terminator

            prevIndexed = indexed
        }

        out.write(0x3B) // Trailer
        return out.toByteArray()
    }

    private fun buildLumaSignature(pixels: IntArray, width: Int, height: Int, sigSize: Int): IntArray {
        val sig = IntArray(sigSize * sigSize)
        for (sy in 0 until sigSize) {
            val y = ((sy + 0.5) * height / sigSize).toInt().coerceIn(0, height - 1)
            val rowOff = y * width
            val sigOff = sy * sigSize
            for (sx in 0 until sigSize) {
                val x = ((sx + 0.5) * width / sigSize).toInt().coerceIn(0, width - 1)
                val argb = pixels[rowOff + x]
                val a = (argb ushr 24) and 0xFF
                if (a < 64) {
                    sig[sigOff + sx] = -1 // transparent sentinel
                } else {
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    sig[sigOff + sx] = (r * 77 + g * 150 + b * 29) ushr 8
                }
            }
        }
        return sig
    }

    private fun visualDistance(a: IntArray, b: IntArray): Double {
        val n = min(a.size, b.size)
        if (n == 0) return 0.0
        var sum = 0L
        // Split into 8x8 blocks (16 blocks on 32x32) so localized blinks / caption flashes stand out
        val blockDiffs = IntArray(16)
        for (i in 0 until n) {
            val va = a[i]
            val vb = b[i]
            val d = when {
                va == -1 && vb == -1 -> 0
                va == -1 || vb == -1 -> 128
                else -> abs(va - vb)
            }
            sum += d
            val x = i and 31
            val y = i ushr 5
            val blk = ((y ushr 3) shl 2) or (x ushr 3)
            blockDiffs[blk] += d
        }
        blockDiffs.sortDescending()
        val meanAll = sum.toDouble() / n.toDouble()
        val topBlocksMean = (blockDiffs[0] + blockDiffs[1]).toDouble() / 128.0 // 2 blocks * 64 px
        return 0.55 * meanAll + 0.45 * topBlocksMean
    }

    private fun subsampleFrames(frames: List<DecodedGifFrame>, targetCount: Int): List<DecodedGifFrame> {
        if (frames.size <= targetCount) return frames
        val keepIndices = selectSpanIndicesPreservingTail(frames.size, targetCount)
        val result = mutableListOf<DecodedGifFrame>()
        for (pos in keepIndices.indices) {
            val idx = keepIndices[pos]
            val nextIdx = if (pos == keepIndices.lastIndex) frames.size else keepIndices[pos + 1]
            var mergedDelay = 0
            for (j in idx until nextIdx) {
                mergedDelay += frames[j].delayMs
            }
            result += frames[idx].copy(delayMs = mergedDelay.coerceAtLeast(20))
        }
        return result
    }

    private fun scaledDimensions(w: Int, h: Int, maxEdge: Int): Pair<Int, Int> {
        val longest = max(w, h)
        if (longest <= maxEdge) return w to h
        val scale = maxEdge.toDouble() / longest.toDouble()
        return (w * scale).roundToInt().coerceIn(1, maxEdge) to (h * scale).roundToInt().coerceIn(1, maxEdge)
    }

    private fun scalePixelsNearestOrBilinear(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val dst = IntArray(dw * dh)
        val xRatio = sw.toDouble() / dw.toDouble()
        val yRatio = sh.toDouble() / dh.toDouble()
        for (dy in 0 until dh) {
            val sy = ((dy + 0.5) * yRatio).toInt().coerceIn(0, sh - 1)
            val srcRow = sy * sw
            val dstRow = dy * dw
            for (dx in 0 until dw) {
                val sx = ((dx + 0.5) * xRatio).toInt().coerceIn(0, sw - 1)
                dst[dstRow + dx] = src[srcRow + sx]
            }
        }
        return dst
    }

    /** Fast 15-bit histogram median-cut color quantizer across sampled opaque pixels of all frames (always including tail). */
    private fun buildMedianCutPalette(frames: List<ScaledFrame>, maxColors: Int): IntArray {
        val hist = IntArray(32768)
        val sampledIndices = if (frames.size <= 64) {
            frames.indices.toList()
        } else {
            selectSpanIndicesPreservingTail(frames.size, 64)
        }
        for (fi in sampledIndices) {
            val px = frames[fi].pixels
            val pxStep = max(1, px.size / 4096)
            var i = 0
            while (i < px.size) {
                val argb = px[i]
                if (((argb ushr 24) and 0xFF) >= 128) {
                    val r5 = (argb ushr 19) and 31
                    val g5 = (argb ushr 11) and 31
                    val b5 = (argb ushr 3) and 31
                    hist[(r5 shl 10) or (g5 shl 5) or b5]++
                }
                i += pxStep
            }
        }
        val activeColors = mutableListOf<Int>()
        for (k in hist.indices) {
            if (hist[k] > 0) activeColors += k
        }
        if (activeColors.isEmpty()) return intArrayOf(0x000000, 0xFFFFFF)

        class ColorBox(val keys: IntArray) {
            var minR = 31; var maxR = 0
            var minG = 31; var maxG = 0
            var minB = 31; var maxB = 0
            var population = 0L

            init {
                for (k in keys) {
                    val r = (k ushr 10) and 31
                    val g = (k ushr 5) and 31
                    val b = k and 31
                    if (r < minR) minR = r; if (r > maxR) maxR = r
                    if (g < minG) minG = g; if (g > maxG) maxG = g
                    if (b < minB) minB = b; if (b > maxB) maxB = b
                    population += hist[k]
                }
            }

            fun longestAxis(): Int {
                val dr = maxR - minR
                val dg = maxG - minG
                val db = maxB - minB
                return when {
                    dg >= dr && dg >= db -> 1
                    dr >= db -> 0
                    else -> 2
                }
            }

            fun volume(): Int = (maxR - minR + 1) * (maxG - minG + 1) * (maxB - minB + 1)

            fun split(): Pair<ColorBox, ColorBox>? {
                if (keys.size < 2) return null
                val axis = longestAxis()
                val sorted = keys.sortedBy { k ->
                    when (axis) {
                        0 -> (k ushr 10) and 31
                        1 -> (k ushr 5) and 31
                        else -> k and 31
                    }
                }.toIntArray()
                val half = population / 2L
                var acc = 0L
                var splitIdx = 1
                for (i in sorted.indices) {
                    acc += hist[sorted[i]]
                    if (acc >= half && i > 0) {
                        splitIdx = i
                        break
                    }
                }
                if (splitIdx <= 0 || splitIdx >= sorted.size) splitIdx = sorted.size / 2
                return ColorBox(sorted.copyOfRange(0, splitIdx)) to ColorBox(sorted.copyOfRange(splitIdx, sorted.size))
            }

            fun averageRgb(): Int {
                var rSum = 0L; var gSum = 0L; var bSum = 0L; var count = 0L
                for (k in keys) {
                    val w = hist[k].toLong()
                    val r = (((k ushr 10) and 31) shl 3) or (((k ushr 10) and 31) ushr 2)
                    val g = (((k ushr 5) and 31) shl 3) or (((k ushr 5) and 31) ushr 2)
                    val b = ((k and 31) shl 3) or ((k and 31) ushr 2)
                    rSum += r * w; gSum += g * w; bSum += b * w; count += w
                }
                if (count == 0L) return 0
                val r = (rSum / count).toInt().coerceIn(0, 255)
                val g = (gSum / count).toInt().coerceIn(0, 255)
                val b = (bSum / count).toInt().coerceIn(0, 255)
                return (r shl 16) or (g shl 8) or b
            }
        }

        val boxes = mutableListOf(ColorBox(activeColors.toIntArray()))
        while (boxes.size < maxColors) {
            val candidate = boxes.filter { it.keys.size >= 2 }
                .maxByOrNull { it.population * it.volume().toLong() }
                ?: break
            val pair = candidate.split() ?: break
            boxes.remove(candidate)
            boxes += pair.first
            boxes += pair.second
        }
        return IntArray(boxes.size) { boxes[it].averageRgb() }
    }

    private fun lzwDecode(data: ByteArray, minCodeSize: Int, expectedPixels: Int): ByteArray {
        val output = ByteArray(expectedPixels)
        if (expectedPixels <= 0 || data.isEmpty()) return output

        val clearCode = 1 shl minCodeSize
        val endCode = clearCode + 1
        val prefix = IntArray(4096)
        val suffix = ByteArray(4096)
        val stack = ByteArray(4096)

        var codeSize = minCodeSize + 1
        var codeMask = (1 shl codeSize) - 1
        var nextCode = clearCode + 2
        var prevCode = -1
        var firstChar = 0

        var bitBuf = 0
        var bitCount = 0
        var dataPos = 0
        var outPos = 0

        fun readCode(): Int {
            while (bitCount < codeSize) {
                if (dataPos >= data.size) return -1
                bitBuf = bitBuf or ((data[dataPos++].toInt() and 0xFF) shl bitCount)
                bitCount += 8
            }
            val code = bitBuf and codeMask
            bitBuf = bitBuf ushr codeSize
            bitCount -= codeSize
            return code
        }

        while (outPos < expectedPixels) {
            val code = readCode()
            if (code < 0 || code == endCode) break
            if (code == clearCode) {
                codeSize = minCodeSize + 1
                codeMask = (1 shl codeSize) - 1
                nextCode = clearCode + 2
                prevCode = -1
                continue
            }
            if (prevCode == -1) {
                if (code >= clearCode) break
                output[outPos++] = code.toByte()
                prevCode = code
                firstChar = code
                continue
            }

            var inCode = code
            var stackPos = 0
            if (code >= nextCode) {
                if (code > nextCode) break
                stack[stackPos++] = firstChar.toByte()
                inCode = prevCode
            }
            while (inCode >= clearCode && stackPos < 4096) {
                stack[stackPos++] = suffix[inCode]
                inCode = prefix[inCode]
            }
            if (inCode >= clearCode || stackPos >= 4096) break
            firstChar = inCode
            stack[stackPos++] = firstChar.toByte()

            while (stackPos > 0 && outPos < expectedPixels) {
                output[outPos++] = stack[--stackPos]
            }

            if (nextCode < 4096) {
                prefix[nextCode] = prevCode
                suffix[nextCode] = firstChar.toByte()
                nextCode++
                if (nextCode == (1 shl codeSize) && codeSize < 12) {
                    codeSize++
                    codeMask = (1 shl codeSize) - 1
                }
            }
            prevCode = code
        }
        return output
    }

    private fun lzwEncode(pixels: ByteArray, minCodeSize: Int, out: ByteArrayOutputStream) {
        val clearCode = 1 shl minCodeSize
        val endCode = clearCode + 1

        val tableSize = 8192 // > 2 * 4096, power of two for fast masking
        val hashMask = tableSize - 1
        val keys = IntArray(tableSize) { -1 }
        val codes = IntArray(tableSize)

        var codeSize = minCodeSize + 1
        var nextCode = endCode + 1

        val subBlock = ByteArray(255)
        var subLen = 0
        var bitBuf = 0
        var bitCount = 0

        fun flushSubBlock() {
            if (subLen > 0) {
                out.write(subLen)
                out.write(subBlock, 0, subLen)
                subLen = 0
            }
        }

        fun emit(code: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                subBlock[subLen++] = (bitBuf and 0xFF).toByte()
                if (subLen == 255) flushSubBlock()
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        fun resetTable() {
            keys.fill(-1)
            nextCode = endCode + 1
            codeSize = minCodeSize + 1
        }

        emit(clearCode)
        if (pixels.isEmpty()) {
            emit(endCode)
            if (bitCount > 0) {
                subBlock[subLen++] = (bitBuf and 0xFF).toByte()
            }
            flushSubBlock()
            return
        }

        var prefix = pixels[0].toInt() and 0xFF
        for (i in 1 until pixels.size) {
            val k = pixels[i].toInt() and 0xFF
            val composite = (prefix shl 8) or k
            var slot = ((composite * 2654435761L).toInt() ushr 19) and hashMask
            var found = -1
            while (keys[slot] != -1) {
                if (keys[slot] == composite) {
                    found = codes[slot]
                    break
                }
                slot = (slot + 1) and hashMask
            }
            if (found != -1) {
                prefix = found
            } else {
                emit(prefix)
                if (nextCode < 4096) {
                    val assigned = nextCode++
                    keys[slot] = composite
                    codes[slot] = assigned
                    if (assigned == (1 shl codeSize) && codeSize < 12) {
                        codeSize++
                    }
                } else {
                    emit(clearCode)
                    resetTable()
                }
                prefix = k
            }
        }

        emit(prefix)
        emit(endCode)
        if (bitCount > 0) {
            subBlock[subLen++] = (bitBuf and 0xFF).toByte()
        }
        flushSubBlock()
    }

    private fun readColorTable(bytes: ByteArray, offset: Int, entries: Int): IntArray {
        val table = IntArray(entries)
        var p = offset
        for (i in 0 until entries) {
            val r = bytes[p++].toInt() and 0xFF
            val g = bytes[p++].toInt() and 0xFF
            val b = bytes[p++].toInt() and 0xFF
            table[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return table
    }

    private fun skipSubBlocks(bytes: ByteArray, start: Int): Int? {
        var pos = start
        while (pos < bytes.size) {
            val len = bytes[pos++].toInt() and 0xFF
            if (len == 0) return pos
            pos += len
            if (pos > bytes.size) return null
        }
        return null
    }

    private fun normalizeDelayCs(delayCs: Int): Int =
        if (delayCs <= 1) 100 else delayCs * 10

    private fun readU16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun writeU16LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
