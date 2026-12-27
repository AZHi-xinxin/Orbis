package me.rerere.rikkahub.data.orbis.workshop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

internal data class WorkshopReferenceCompressionSpec(
    val maxBytes: Int,
    val maxLongEdges: List<Int>,
    val jpegQualities: List<Int>,
)

internal fun compressionSpecFor(mode: WorkshopReferenceUploadCompression): WorkshopReferenceCompressionSpec? =
    when (mode) {
        WorkshopReferenceUploadCompression.ORIGINAL -> null
        WorkshopReferenceUploadCompression.BALANCED -> WorkshopReferenceCompressionSpec(
            maxBytes = 800 * 1024,
            maxLongEdges = listOf(1536, 1280, 1024, 768),
            jpegQualities = listOf(88, 80, 72, 64, 56),
        )
        WorkshopReferenceUploadCompression.COMPACT -> WorkshopReferenceCompressionSpec(
            maxBytes = 240 * 1024,
            maxLongEdges = listOf(1024, 800, 640, 512, 384),
            jpegQualities = listOf(82, 74, 66, 58, 50, 42),
        )
    }

internal fun shouldCompressReference(
    fileBytes: Long,
    width: Int,
    height: Int,
    spec: WorkshopReferenceCompressionSpec,
): Boolean {
    if (fileBytes <= 0L || width <= 0 || height <= 0) return false
    val maxEdge = spec.maxLongEdges.firstOrNull() ?: Int.MAX_VALUE
    return fileBytes > spec.maxBytes.toLong() || maxOf(width, height) > maxEdge
}

internal fun computeCompressedDimensions(width: Int, height: Int, maxLongEdge: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || maxLongEdge <= 0) return width.coerceAtLeast(1) to height.coerceAtLeast(1)
    val longest = maxOf(width, height)
    if (longest <= maxLongEdge) return width to height
    val scale = maxLongEdge.toDouble() / longest.toDouble()
    val w = (width * scale).roundToInt().coerceIn(1, maxLongEdge)
    val h = (height * scale).roundToInt().coerceIn(1, maxLongEdge)
    return w to h
}

/**
 * Picks the highest-resolution / highest-quality JPEG payload within [spec.maxBytes].
 * Falls back to the smallest candidate strictly smaller than [originalBytes] if even the
 * smallest step exceeds [spec.maxBytes], or returns null to keep the original untouched.
 */
internal fun chooseBestCompressedAttempt(
    spec: WorkshopReferenceCompressionSpec,
    originalBytes: Long,
    encode: (maxLongEdge: Int, quality: Int) -> ByteArray?,
): ByteArray? {
    var smallest: ByteArray? = null
    for (edge in spec.maxLongEdges) {
        for (quality in spec.jpegQualities) {
            val encoded = encode(edge, quality) ?: continue
            if (encoded.isEmpty()) continue
            if (smallest == null || encoded.size < smallest.size) {
                smallest = encoded
            }
            if (encoded.size <= spec.maxBytes) {
                return encoded
            }
        }
    }
    return smallest?.takeIf { it.size.toLong() < originalBytes }
}

internal class PreparedWorkshopUploadReferences(
    val files: List<File>,
    private val tempFiles: List<File>,
) {
    fun cleanup() {
        tempFiles.forEach { file -> runCatching { file.delete() } }
    }
}

/**
 * Prepares temporary compressed copies of reference images for upload when requested by the user.
 * Original workshop assets on disk are NEVER modified or deleted.
 */
internal fun prepareWorkshopUploadReferences(
    context: Context,
    originals: List<File>,
    mode: WorkshopReferenceUploadCompression,
): PreparedWorkshopUploadReferences {
    val spec = compressionSpecFor(mode)
        ?: return PreparedWorkshopUploadReferences(originals, emptyList())
    if (originals.isEmpty()) return PreparedWorkshopUploadReferences(originals, emptyList())

    val cacheDir = File(context.cacheDir, "orbis-workshop-upload").apply { mkdirs() }
    val outFiles = ArrayList<File>(originals.size)
    val tempFiles = ArrayList<File>()
    for (source in originals) {
        val compressed = runCatching { compressSingleReference(source, cacheDir, spec) }.getOrNull()
        if (compressed != null) {
            outFiles += compressed
            tempFiles += compressed
        } else {
            outFiles += source
        }
    }
    return PreparedWorkshopUploadReferences(outFiles, tempFiles)
}

private fun compressSingleReference(
    source: File,
    cacheDir: File,
    spec: WorkshopReferenceCompressionSpec,
): File? {
    if (!source.isFile) return null
    val originalSize = source.length()
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(source.absolutePath, bounds)
    if (!shouldCompressReference(originalSize, bounds.outWidth, bounds.outHeight, spec)) {
        return null
    }

    val topEdge = spec.maxLongEdges.first()
    var sample = 1
    while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > topEdge * 2) {
        sample *= 2
    }
    val decoded = BitmapFactory.decodeFile(
        source.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sample },
    ) ?: return null

    // Flatten any transparent PNG/WebP onto white so JPEG never renders transparent areas black.
    val baseBitmap = if (decoded.hasAlpha()) {
        val opaque = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        Canvas(opaque).apply {
            drawColor(Color.WHITE)
            drawBitmap(decoded, 0f, 0f, null)
        }
        decoded.recycle()
        opaque
    } else {
        decoded
    }

    val scaledCache = LinkedHashMap<Int, Bitmap>()
    try {
        val bytes = chooseBestCompressedAttempt(spec, originalSize) { edge, quality ->
            val bitmap = scaledCache.getOrPut(edge) {
                val (tw, th) = computeCompressedDimensions(baseBitmap.width, baseBitmap.height, edge)
                if (tw == baseBitmap.width && th == baseBitmap.height) {
                    baseBitmap
                } else {
                    Bitmap.createScaledBitmap(baseBitmap, tw, th, true)
                }
            }
            ByteArrayOutputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) null
                else out.toByteArray()
            }
        } ?: return null

        val target = File(cacheDir, "ref-${UUID.randomUUID()}.jpg")
        target.writeBytes(bytes)
        return target
    } finally {
        scaledCache.values.distinct().forEach { bmp ->
            if (bmp !== baseBitmap) bmp.recycle()
        }
        baseBitmap.recycle()
    }
}
