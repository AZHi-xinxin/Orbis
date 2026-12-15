package me.rerere.rikkahub.data.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.resolveLocalFileFromUri
import me.rerere.ai.util.toCanonicalFileUriString
import me.rerere.rikkahub.data.orbis.gif.OrbisGifCodec
import me.rerere.rikkahub.data.orbis.gif.OrbisGifLimits
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val ORBIS_GIF_FRAME_CACHE_DIR = "orbis-gif-frames"
private const val ORBIS_GIF_FRAME_CACHE_TTL_MS = 86_400_000L
private const val ORBIS_GIF_MAX_FRAMES_PER_TURN = 8
private const val ORBIS_GIF_MAX_FRAME_EDGE_PX = 512

internal sealed class PreparedAnimatedGifResult {
    /** Not an animated GIF (PNG/JPEG/WebP or single-frame static GIF) -> keep original part untouched. */
    data object NotAnimatedGif : PreparedAnimatedGifResult()

    /** Multi-frame animated GIF expanded into chronological keyframe image URLs + timing metadata. */
    data class Expanded(
        val totalFrames: Int,
        val totalDurationMs: Int,
        val keyframeTimestampsMs: List<Int>,
        val keyframeImageUrls: List<String>,
    ) : PreparedAnimatedGifResult()
}

/**
 * Per-turn frozen animated GIF projection carrier for `GenerationLoop`:
 * - Resolves the latest USER turn via [findCurrentTurnEligibleUserIndex] (never backtracks over
 *   synthetic, sentinel/event, or recalled USER messages).
 * - Freezes expanded keyframes on first step so in-turn tool continuations and retries never
 *   re-decode or rearrange GIF keyframes mid-turn.
 */
internal class OrbisAnimatedGifTurn(
    private val modelSupportsImages: Boolean,
    private val maxFramesPerGif: Int = OrbisGifLimits.DEFAULT_VISION_KEYFRAMES,
    private val maxTotalGifFramesPerTurn: Int = ORBIS_GIF_MAX_FRAMES_PER_TURN,
    private val expandGif: suspend (UIMessagePart.Image, Int) -> PreparedAnimatedGifResult,
) {
    private var initialized: Boolean = false
    private var frozenMessageId: Uuid? = null
    private var frozenResultsByPartIndex: Map<Int, PreparedAnimatedGifResult.Expanded> = emptyMap()

    suspend fun project(messages: List<UIMessage>): List<UIMessage> {
        if (!modelSupportsImages) return messages
        val latestUserIndex = findCurrentTurnEligibleUserIndex(messages)
        if (!initialized) {
            initialized = true
            if (latestUserIndex >= 0) {
                val targetMessage = messages[latestUserIndex]
                frozenMessageId = targetMessage.id
                var remainingBudget = maxTotalGifFramesPerTurn.coerceAtLeast(1)
                val expandedMap = linkedMapOf<Int, PreparedAnimatedGifResult.Expanded>()
                targetMessage.parts.forEachIndexed { partIdx, part ->
                    if (part !is UIMessagePart.Image || remainingBudget <= 0) return@forEachIndexed
                    val budgetForThisGif = minOf(maxFramesPerGif.coerceIn(2, 6), remainingBudget)
                    val expanded = expandGif(part, budgetForThisGif)
                    if (expanded is PreparedAnimatedGifResult.Expanded && expanded.keyframeImageUrls.size > 1) {
                        expandedMap[partIdx] = expanded
                        remainingBudget = (remainingBudget - expanded.keyframeImageUrls.size).coerceAtLeast(0)
                    }
                }
                frozenResultsByPartIndex = expandedMap
            } else {
                frozenMessageId = null
                frozenResultsByPartIndex = emptyMap()
            }
        }

        if (latestUserIndex < 0 || frozenMessageId == null || frozenResultsByPartIndex.isEmpty()) return messages
        val targetMessage = messages[latestUserIndex]
        if (targetMessage.id != frozenMessageId) return messages

        var changed = false
        val projectedParts = buildList<UIMessagePart> {
            targetMessage.parts.forEachIndexed { partIdx, part ->
                val expanded = if (part is UIMessagePart.Image) frozenResultsByPartIndex[partIdx] else null
                if (expanded == null) {
                    add(part)
                } else {
                    changed = true
                    add(
                        OrbisAttachmentMaterialFormat.animatedGifKeyFramesPart(
                            totalFrames = expanded.totalFrames,
                            totalDurationMs = expanded.totalDurationMs,
                            keyframeTimestampsMs = expanded.keyframeTimestampsMs,
                        )
                    )
                    expanded.keyframeImageUrls.forEach { frameUrl ->
                        add(UIMessagePart.Image(frameUrl))
                    }
                }
            }
        }
        if (!changed) return messages
        return messages.mapIndexed { idx, msg ->
            if (idx == latestUserIndex) msg.copy(parts = projectedParts) else msg
        }
    }
}

/**
 * Projects multi-frame animated GIF images in the CURRENT real human user turn into chronological
 * motion/text keyframes so vision models that only read static frames (OpenAI/GPT/DeepSeek/Claude/etc.)
 * can understand the full GIF animation, while the chat UI keeps rendering a single animated GIF.
 *
 * Historical turns and trailing synthetic/event/recalled USER turns never re-expand older GIFs.
 */
internal suspend fun projectOrbisAnimatedGifForRequest(
    messages: List<UIMessage>,
    modelSupportsImages: Boolean,
    maxFramesPerGif: Int = OrbisGifLimits.DEFAULT_VISION_KEYFRAMES,
    maxTotalGifFramesPerTurn: Int = ORBIS_GIF_MAX_FRAMES_PER_TURN,
    expandGif: suspend (UIMessagePart.Image, Int) -> PreparedAnimatedGifResult,
): List<UIMessage> {
    if (!modelSupportsImages) return messages
    return OrbisAnimatedGifTurn(
        modelSupportsImages = modelSupportsImages,
        maxFramesPerGif = maxFramesPerGif,
        maxTotalGifFramesPerTurn = maxTotalGifFramesPerTurn,
        expandGif = expandGif,
    ).project(messages)
}

/**
 * Android-side deterministic GIF keyframe renderer & disk cache.
 * Composites transparent GIF pixels over a light neutral matte so dark meme captions stay readable.
 */
internal suspend fun prepareAndroidAnimatedGifKeyFrames(
    context: Context,
    image: UIMessagePart.Image,
    maxFrames: Int,
): PreparedAnimatedGifResult = withContext(Dispatchers.IO) {
    val file = resolveLocalFileUrl(image.url) ?: return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    if (!file.isFile || file.length() !in 14L..OrbisGifLimits.MAX_DECODE_BYTES.toLong()) {
        return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    }

    // Fast magic-byte check before reading the entire file
    val header = ByteArray(6)
    val readHead = runCatching {
        file.inputStream().use { it.read(header) }
    }.getOrDefault(0)
    if (readHead < 6 || !OrbisGifCodec.isGifHeader(header)) {
        return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    }

    val bytes = runCatching { file.readBytes() }.getOrNull()
        ?: return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    val probed = OrbisGifCodec.probe(bytes)
        ?: return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    if (!probed.isAnimated) {
        return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    }

    val fullSpan = runCatching { OrbisGifCodec.decodeKeyFrames(bytes, maxKeyFrames = maxFrames) }.getOrNull()
        ?: return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    if (fullSpan.totalFrameCount <= 1 || fullSpan.keyframes.size <= 1) {
        return@withContext PreparedAnimatedGifResult.NotAnimatedGif
    }

    val cacheRoot = File(context.cacheDir, ORBIS_GIF_FRAME_CACHE_DIR).apply { mkdirs() }
    pruneStaleCacheDirs(cacheRoot, System.currentTimeMillis() - ORBIS_GIF_FRAME_CACHE_TTL_MS)

    val cacheKey = sha256Hex("${file.canonicalPath}|${file.length()}|${file.lastModified()}|$maxFrames|v2").take(24)
    val frameDir = File(cacheRoot, cacheKey).apply { mkdirs() }

    val urls = mutableListOf<String>()
    val timestamps = mutableListOf<Int>()
    for ((idx, frame) in fullSpan.keyframes.withIndex()) {
        val outFile = File(frameDir, "frame_${idx}_${frame.timestampMs}.jpg")
        if (!outFile.isFile || outFile.length() <= 0L) {
            val saved = renderArgbPixelsToJpeg(
                pixels = frame.pixels,
                width = fullSpan.width,
                height = fullSpan.height,
                maxEdge = ORBIS_GIF_MAX_FRAME_EDGE_PX,
                outputFile = outFile,
            )
            if (!saved) continue
        }
        urls += outFile.toCanonicalFileUriString()
        timestamps += frame.timestampMs
    }

    if (urls.size <= 1) {
        PreparedAnimatedGifResult.NotAnimatedGif
    } else {
        PreparedAnimatedGifResult.Expanded(
            totalFrames = fullSpan.totalFrameCount,
            totalDurationMs = fullSpan.totalDurationMs,
            keyframeTimestampsMs = timestamps,
            keyframeImageUrls = urls,
        )
    }
}

private fun resolveLocalFileUrl(url: String): File? = resolveLocalFileFromUri(url)

private fun renderArgbPixelsToJpeg(
    pixels: IntArray,
    width: Int,
    height: Int,
    maxEdge: Int,
    outputFile: File,
): Boolean {
    if (width <= 0 || height <= 0 || pixels.size < width * height) return false
    var srcBitmap: Bitmap? = null
    var flatBitmap: Bitmap? = null
    var scaledBitmap: Bitmap? = null
    return try {
        srcBitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        flatBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(flatBitmap)
        canvas.drawColor(Color.rgb(247, 247, 247))
        canvas.drawBitmap(srcBitmap, 0f, 0f, null)

        val longest = max(width, height)
        val finalBitmap = if (longest > maxEdge) {
            val scale = maxEdge.toDouble() / longest.toDouble()
            val tw = (width * scale).roundToInt().coerceIn(1, maxEdge)
            val th = (height * scale).roundToInt().coerceIn(1, maxEdge)
            Bitmap.createScaledBitmap(flatBitmap, tw, th, true).also { scaledBitmap = it }
        } else {
            flatBitmap
        }
        val tmp = File(outputFile.parentFile, "${outputFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, fos)
        }
        if (tmp.renameTo(outputFile)) true else {
            tmp.copyTo(outputFile, overwrite = true)
            tmp.delete()
            outputFile.isFile && outputFile.length() > 0L
        }
    } catch (_: Exception) {
        false
    } finally {
        scaledBitmap?.recycle()
        flatBitmap?.recycle()
        srcBitmap?.recycle()
    }
}

private fun pruneStaleCacheDirs(root: File, cutoffMs: Long) {
    val children = root.listFiles() ?: return
    for (child in children) {
        if (child.lastModified() < cutoffMs) {
            runCatching { child.deleteRecursively() }
        }
    }
}

private fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
