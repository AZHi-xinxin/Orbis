package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Base64
import me.rerere.rikkahub.data.orbis.OrbisStickerImages
import me.rerere.rikkahub.data.orbis.gif.OrbisGifCodec
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

internal object MarketStickerLimits {
    const val MAX_UPLOAD_BYTES = 80 * 1024
    const val MAX_GIF_UPLOAD_BYTES = 512 * 1024
    const val MAX_GIF_FRAMES = 300
    const val MAX_SOURCE_READ_BYTES = 16 * 1024 * 1024
    const val MAX_DIMENSION = 320
    const val MAX_SOURCE_DIMENSION = 8192

    fun maxBytesForFormat(format: String): Int =
        if (format.equals("gif", ignoreCase = true)) MAX_GIF_UPLOAD_BYTES else MAX_UPLOAD_BYTES
}

internal data class CompressedMarketSticker(
    val bytes: ByteArray,
    val base64: String,
    val format: String,
    val width: Int,
    val height: Int,
    val animated: Boolean = false,
    val frameCount: Int = 1,
    val originalBytes: Int = bytes.size,
) {
    val marketLimitBytes: Int get() = MarketStickerLimits.maxBytesForFormat(format)
}

/**
 * Pure byte-level market sticker guard (JVM unit-testable).
 * Supports static PNG/JPG/WebP and GIF (static or animated); still rejects APNG and animated WebP.
 */
internal fun assertSupportedMarketStickerBytes(bytes: ByteArray) {
    require(bytes.isNotEmpty()) { "图片内容为空" }
    if (OrbisGifCodec.isGifHeader(bytes)) return
    assertStaticStickerBytes(bytes)
}

/**
 * Pure-JVM GIF market compressor entry point (also called by [compressStickerForMarket]).
 */
internal fun compressGifStickerForMarket(
    rawBytes: ByteArray,
    maxGifBytes: Int = MarketStickerLimits.MAX_GIF_UPLOAD_BYTES,
    maxEdge: Int = MarketStickerLimits.MAX_DIMENSION,
    maxFrames: Int = MarketStickerLimits.MAX_GIF_FRAMES,
): CompressedMarketSticker {
    val limitBytes = maxGifBytes.coerceIn(16 * 1024, MarketStickerLimits.MAX_GIF_UPLOAD_BYTES)
    val res = OrbisGifCodec.compressAnimatedGif(rawBytes, maxBytes = limitBytes, maxEdge = maxEdge, maxFrames = maxFrames)
    val info = OrbisStickerImages.inspect(res.bytes)
    require(info.format == "gif" && info.width <= maxEdge && info.height <= maxEdge) {
        "GIF 动图压缩结果校验未通过，请换一张动图重试"
    }
    return CompressedMarketSticker(
        bytes = res.bytes,
        base64 = java.util.Base64.getEncoder().encodeToString(res.bytes),
        format = "gif",
        width = info.width,
        height = info.height,
        animated = res.frameCount > 1,
        frameCount = res.frameCount,
        originalBytes = rawBytes.size,
    )
}

/**
 * Unified market sticker compressor:
 * - GIF (animated or static) -> preserves animation and compresses to <= 512 KB, <= 320px.
 * - Static PNG/JPG/WebP -> compresses to <= 80 KB, <= 320px.
 */
internal fun compressStickerForMarket(
    rawBytes: ByteArray,
    maxStaticBytes: Int = MarketStickerLimits.MAX_UPLOAD_BYTES,
    maxGifBytes: Int = MarketStickerLimits.MAX_GIF_UPLOAD_BYTES,
    maxEdge: Int = MarketStickerLimits.MAX_DIMENSION,
): CompressedMarketSticker {
    assertSupportedMarketStickerBytes(rawBytes)
    if (OrbisGifCodec.isGifHeader(rawBytes)) {
        return compressGifStickerForMarket(rawBytes, maxGifBytes = maxGifBytes, maxEdge = maxEdge)
    }
    return compressStaticStickerForMarket(rawBytes, maxStaticBytes = maxStaticBytes, maxEdge = maxEdge)
}

/**
 * Pure byte-level static-image guard (JVM unit-testable).
 * Strictly rejects GIF, APNG (acTL/fcTL/fdAT), and animated WebP (VP8X anim bit / ANIM / ANMF).
 */
internal fun assertStaticStickerBytes(bytes: ByteArray) {
    require(bytes.isNotEmpty()) { "图片内容为空" }
    if (bytes.size >= 6) {
        val header = String(bytes, 0, 6, Charsets.US_ASCII)
        require(header != "GIF87a" && header != "GIF89a") {
            "仅支持静态图片，不支持 GIF 动图"
        }
    }
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
    ) {
        var offset = 8
        while (offset + 12 <= bytes.size) {
            val len = ((bytes[offset].toInt() and 0xFF).toLong() shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF).toLong() shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF).toLong() shl 8) or
                (bytes[offset + 3].toInt() and 0xFF).toLong()
            if (len > bytes.size - offset - 12L) break
            val kind = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            require(kind != "acTL" && kind != "fcTL" && kind != "fdAT") {
                "仅支持静态图片，不支持 APNG 动图"
            }
            offset += len.toInt() + 12
            if (kind == "IEND") break
        }
        return
    }
    if (bytes.size >= 12 &&
        String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
    ) {
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val kind = String(bytes, offset, 4, Charsets.US_ASCII)
            val len = (bytes[offset + 4].toInt() and 0xFF).toLong() or
                ((bytes[offset + 5].toInt() and 0xFF).toLong() shl 8) or
                ((bytes[offset + 6].toInt() and 0xFF).toLong() shl 16) or
                ((bytes[offset + 7].toInt() and 0xFF).toLong() shl 24)
            if (len > bytes.size - offset - 8L) break
            require(kind != "ANIM" && kind != "ANMF") {
                "仅支持静态图片，不支持 WebP 动图"
            }
            if (kind == "VP8X" && len >= 10L) {
                val flags = bytes[offset + 8].toInt() and 0xFF
                require((flags and 0x02) == 0) {
                    "仅支持静态图片，不支持 WebP 动图"
                }
            }
            offset += 8 + len.toInt() + (len.toInt() and 1)
        }
    }
}

internal fun marketStickerScaledSize(
    width: Int,
    height: Int,
    maxEdge: Int = MarketStickerLimits.MAX_DIMENSION,
): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxEdge > 0) { "图片尺寸无效" }
    val longest = max(width, height)
    if (longest <= maxEdge) return width to height
    val scale = maxEdge.toDouble() / longest.toDouble()
    val w = (width * scale).roundToInt().coerceIn(1, maxEdge)
    val h = (height * scale).roundToInt().coerceIn(1, maxEdge)
    return w to h
}

internal fun readMarketStickerSource(context: Context, uri: Uri): ByteArray {
    require(uri.scheme == "content") { "请通过系统图片选择器选择图片" }
    val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取所选图片")
    stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            require(total <= MarketStickerLimits.MAX_SOURCE_READ_BYTES) {
                "原图文件过大（超过 16 MB），请换一张较小的静态图"
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}

internal fun compressStaticStickerForMarket(
    rawBytes: ByteArray,
    maxStaticBytes: Int = MarketStickerLimits.MAX_UPLOAD_BYTES,
    maxEdge: Int = MarketStickerLimits.MAX_DIMENSION,
): CompressedMarketSticker {
    assertStaticStickerBytes(rawBytes)
    val effectiveLimitBytes = maxStaticBytes.coerceIn(16 * 1024, MarketStickerLimits.MAX_UPLOAD_BYTES)
    val effectiveMaxEdge = maxEdge.coerceIn(64, MarketStickerLimits.MAX_DIMENSION)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
    require(bounds.outWidth in 1..MarketStickerLimits.MAX_SOURCE_DIMENSION &&
        bounds.outHeight in 1..MarketStickerLimits.MAX_SOURCE_DIMENSION) {
        "图片格式不受支持或分辨率过高"
    }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= effectiveMaxEdge) {
        sample *= 2
    }
    val decoded = BitmapFactory.decodeByteArray(
        rawBytes,
        0,
        rawBytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample },
    ) ?: error("无法解码所选图片，仅支持静态 PNG / JPG / WebP 或 GIF 动图")

    val webpFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        @Suppress("DEPRECATION")
        Bitmap.CompressFormat.WEBP
    }

    try {
        val edgeSteps = listOf(effectiveMaxEdge, 256, 200, 160).filter { it <= effectiveMaxEdge }.distinct()
        val qualitySteps = listOf(80, 68, 56, 44, 34)
        for (edge in edgeSteps) {
            val (targetW, targetH) = marketStickerScaledSize(decoded.width, decoded.height, edge)
            val candidate = if (decoded.width == targetW && decoded.height == targetH) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            }
            try {
                for (format in listOf(webpFormat, Bitmap.CompressFormat.JPEG)) {
                    for (quality in qualitySteps) {
                        val out = ByteArrayOutputStream()
                        val ok = candidate.compress(format, quality, out)
                        if (!ok) continue
                        val encoded = out.toByteArray()
                        if (encoded.isNotEmpty() && encoded.size <= effectiveLimitBytes) {
                            assertStaticStickerBytes(encoded)
                            val info = OrbisStickerImages.inspect(encoded)
                            if (info.width <= effectiveMaxEdge &&
                                info.height <= effectiveMaxEdge
                            ) {
                                return CompressedMarketSticker(
                                    bytes = encoded,
                                    base64 = Base64.encodeToString(encoded, Base64.NO_WRAP),
                                    format = info.format,
                                    width = info.width,
                                    height = info.height,
                                    animated = false,
                                    frameCount = 1,
                                    originalBytes = rawBytes.size,
                                )
                            }
                        }
                    }
                }
            } finally {
                if (candidate !== decoded) candidate.recycle()
            }
        }
        error("静态表情超过市场大小限制（最大不得超过 ${effectiveLimitBytes / 1024} KB，自动压缩后仍超出），请裁剪或换一张更简洁的图片。")
    } finally {
        decoded.recycle()
    }
}
