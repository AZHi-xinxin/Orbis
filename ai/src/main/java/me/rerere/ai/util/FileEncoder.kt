package me.rerere.ai.util

import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import android.util.Base64OutputStream
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File

private val supportedTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
)

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

internal data class EncodedImageCacheKey(
    val path: String,
    val lastModified: Long,
    val fileLength: Long,
    val maxDimension: Int,
    val maxPixels: Long,
    val quality: Int,
)

/**
 * Bounded process-local LRU cache for encoded local image files.
 * Prevents multi-step tool loops (e.g. 50–100 Encounter steps in one turn) from re-decoding and
 * re-JPEG-encoding the same historical chat photo from disk on every single step.
 */
internal object EncodedImageFileCache {
    private const val MAX_TOTAL_CHARS = 20 * 1024 * 1024
    private const val MAX_ENTRY_CHARS = 6 * 1024 * 1024

    private val entries = LinkedHashMap<EncodedImageCacheKey, Pair<String, String>>(16, 0.75f, true)
    private var totalChars: Int = 0

    @Synchronized
    fun get(key: EncodedImageCacheKey): Pair<String, String>? = entries[key]

    @Synchronized
    fun put(key: EncodedImageCacheKey, value: Pair<String, String>) {
        val entrySize = value.first.length
        if (entrySize <= 0 || entrySize > MAX_ENTRY_CHARS) return
        val previous = entries.put(key, value)
        if (previous != null) {
            totalChars -= previous.first.length
        }
        totalChars += entrySize
        val iterator = entries.entries.iterator()
        while (totalChars > MAX_TOTAL_CHARS && iterator.hasNext()) {
            val eldest = iterator.next()
            totalChars -= eldest.value.first.length
            iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalChars = 0
    }

    @Synchronized
    fun size(): Int = entries.size
}

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

/**
 * Resolves a local `file:` URI (supporting both canonical RFC 8089 `file:///...` and JVM
 * `File.toURI()`'s single-slash `file:/...`) while rejecting non-empty authorities.
 */
fun resolveLocalFileFromUri(url: String): File? {
    if (!url.startsWith("file:", ignoreCase = true)) return null
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("file", ignoreCase = true) || !uri.authority.isNullOrEmpty()) return null
    val path = uri.path?.takeIf { it.isNotEmpty() } ?: return null
    return File(path)
}

/**
 * Produces a canonical RFC 8089 `file:///...` URI (three slashes, empty authority) rather than
 * `File.toURI()`'s single-slash `file:/...`, ensuring compatibility with both `file://` prefix
 * checks and standard URI parsers on Android and JVM.
 */
fun File.toCanonicalFileUriString(): String =
    java.net.URI("file", "", absoluteFile.path, null).toASCIIString()

internal const val DEFAULT_IMAGE_MAX_DIMENSION = 10_000
internal const val DEFAULT_IMAGE_MAX_PIXELS = 5_000_000L
internal const val DEFAULT_IMAGE_JPEG_QUALITY = 85

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> = runCatching {
    when {
        this.url.startsWith("file:", ignoreCase = true) -> {
            val file = resolveLocalFileFromUri(this.url)
                ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val canonicalPath = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            val cacheKey = EncodedImageCacheKey(
                path = canonicalPath,
                lastModified = file.lastModified(),
                fileLength = file.length(),
                maxDimension = DEFAULT_IMAGE_MAX_DIMENSION,
                maxPixels = DEFAULT_IMAGE_MAX_PIXELS,
                quality = DEFAULT_IMAGE_JPEG_QUALITY,
            )
            val (encoded, outputMimeType) = EncodedImageFileCache.get(cacheKey) ?: run {
                val mimeType = file.guessMimeType().getOrThrow()
                // 统一进行压缩处理（按文件指纹缓存，避免多步工具循环重复解码压缩）
                file.compressAndEncode(
                    mimeType = mimeType,
                    maxDimension = DEFAULT_IMAGE_MAX_DIMENSION,
                    maxPixels = DEFAULT_IMAGE_MAX_PIXELS,
                    quality = DEFAULT_IMAGE_JPEG_QUALITY,
                ).also { encodedPair ->
                    EncodedImageFileCache.put(cacheKey, encodedPair)
                }
            }
            EncodedImage(
                base64 = if (withPrefix) "data:$outputMimeType;base64,$encoded" else encoded,
                mimeType = outputMimeType
            )
        }

        this.url.startsWith("data:") -> {
            encodeImageDataUri(url, withPrefix)
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

/** In-memory images use the same prefix contract as file-backed images. No disk cache is needed. */
internal fun encodeImageDataUri(url: String, withPrefix: Boolean): EncodedImage {
    val comma = url.indexOf(',')
    require(url.startsWith("data:") && comma > 5 && comma < url.lastIndex) {
        "Invalid image data URI"
    }
    val metadata = url.substring(5, comma).split(';')
    val mimeType = metadata.first()
    require(mimeType.startsWith("image/", ignoreCase = true) &&
        metadata.last().equals("base64", ignoreCase = true)) { "Expected a base64 image data URI" }
    return EncodedImage(base64 = if (withPrefix) url else url.substring(comma + 1), mimeType = mimeType)
}

data class EncodedWireVideo(
    val base64: String,
    val mimeType: String,
    val byteSize: Int,
)

const val ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES: Long = 14L * 1024L * 1024L // 14 MiB raw (~18.7 MiB base64, safely under Gemini 20 MiB inlineData cap)

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file:", ignoreCase = true) -> {
            val file = resolveLocalFileFromUri(this.url)
                ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val encoded = file.encodeToBase64Streaming()
            if (withPrefix) "data:video/mp4;base64,$encoded" else encoded
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

/**
 * Pure-JVM bounded wire encoder for native video passthrough (e.g. Gemini inlineData).
 * Sniffs real container magic bytes first (fallback to extension) and rejects empty or oversized files.
 */
fun UIMessagePart.Video.encodeWireVideo(
    maxBytes: Long? = ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES,
): Result<EncodedWireVideo> = runCatching {
    val uri = java.net.URI(url)
    require(uri.scheme.equals("file", ignoreCase = true) && uri.authority.isNullOrEmpty()) {
        "Unsupported video URL scheme: $url"
    }
    val filePath = uri.path ?: throw IllegalArgumentException("Invalid file URI: $url")
    val file = File(filePath)
    require(file.isFile) { "Video file does not exist: $url" }
    val size = file.length()
    require(size > 0L) { "Video file is empty: $url" }
    if (maxBytes != null) {
        require(size <= maxBytes) { "Video file exceeds wire limit ($size > $maxBytes bytes)" }
    }
    val bytes = file.readBytes()
    val mimeType = detectVideoMimeFromBytes(bytes, file.name)
        ?: throw IllegalArgumentException("Unsupported or unrecognized video format: ${file.name}")
    val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
    EncodedWireVideo(
        base64 = encoded,
        mimeType = mimeType,
        byteSize = bytes.size,
    )
}

fun detectVideoMimeFromBytes(bytes: ByteArray, fileName: String = ""): String? {
    if (bytes.size >= 12 &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        return when {
            brand.startsWith("qt") -> "video/quicktime"
            brand.startsWith("3g") -> "video/3gpp"
            else -> "video/mp4"
        }
    }
    if (bytes.size >= 4 &&
        (bytes[0].toInt() and 0xFF) == 0x1A &&
        (bytes[1].toInt() and 0xFF) == 0x45 &&
        (bytes[2].toInt() and 0xFF) == 0xDF &&
        (bytes[3].toInt() and 0xFF) == 0xA3
    ) {
        val lower = fileName.lowercase()
        return if (lower.endsWith(".mkv")) "video/x-matroska" else "video/webm"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'A'.code.toByte() && bytes[9] == 'V'.code.toByte() &&
        bytes[10] == 'I'.code.toByte() && bytes[11] == ' '.code.toByte()
    ) {
        return "video/x-msvideo"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
        bytes[2] == 'V'.code.toByte() && bytes[3].toInt() == 1
    ) {
        return "video/x-flv"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
        bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
    ) {
        return "video/ogg"
    }
    return when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "3gp", "3gpp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"
        "mpeg", "mpg" -> "video/mpeg"
        else -> null
    }
}

data class EncodedWireAudio(
    val base64: String,
    val format: String,
    val mimeType: String,
    val byteSize: Int,
)

const val ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES: Long = 1_258_291L // 1.2 MiB exact contract with ST

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file:", ignoreCase = true) -> {
            val file = resolveLocalFileFromUri(this.url)
                ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val encoded = file.encodeToBase64Streaming()
            if (withPrefix) "data:audio/mp3;base64,$encoded" else encoded
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

/**
 * Pure-JVM wire encoder for current-turn native audio input.
 * Uses magic bytes first (fallback to extension) and rejects empty or oversized files.
 */
fun UIMessagePart.Audio.encodeWireAudio(
    maxBytes: Long? = ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES,
): Result<EncodedWireAudio> = runCatching {
    val uri = java.net.URI(url)
    require(uri.scheme.equals("file", ignoreCase = true) && uri.authority.isNullOrEmpty()) {
        "Unsupported audio URL scheme: $url"
    }
    val filePath = uri.path ?: throw IllegalArgumentException("Invalid file URI: $url")
    val file = File(filePath)
    require(file.isFile) { "Audio file does not exist: $url" }
    val size = file.length()
    require(size > 0L) { "Audio file is empty: $url" }
    if (maxBytes != null) {
        require(size <= maxBytes) { "Audio file exceeds wire limit ($size > $maxBytes bytes)" }
    }
    val bytes = file.readBytes()
    val format = detectAudioFormatFromBytes(bytes, file.name)
        ?: throw IllegalArgumentException("Unsupported or unrecognized audio format: ${file.name}")
    val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
    EncodedWireAudio(
        base64 = encoded,
        format = format,
        mimeType = audioFormatToMime(format),
        byteSize = bytes.size,
    )
}

internal fun detectAudioFormatFromBytes(bytes: ByteArray, fileName: String = ""): String? {
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
        bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()
    ) {
        return "wav"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
    ) {
        return "mp3"
    }
    if (bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0xFF &&
        (bytes[1].toInt() and 0xE0) == 0xE0 &&
        (bytes[1].toInt() and 0x06) != 0x00 // exclude AAC ADTS (layer bits == 00)
    ) {
        return "mp3"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
        bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
    ) {
        return "ogg"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
        bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
    ) {
        return "flac"
    }
    if (bytes.size >= 8 &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) {
        return "m4a"
    }
    return when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "mp3"
        "wav" -> "wav"
        "ogg", "opus" -> "ogg"
        "flac" -> "flac"
        "m4a", "mp4", "aac" -> "m4a"
        else -> null
    }
}

internal fun audioFormatToMime(format: String): String = when (format.lowercase()) {
    "mp3" -> "audio/mpeg"
    "wav" -> "audio/wav"
    "ogg" -> "audio/ogg"
    "flac" -> "audio/flac"
    "m4a" -> "audio/mp4"
    else -> "application/octet-stream"
}

private fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = 10_000,
    maxPixels: Long = 16_000_000L,
    quality: Int = 85
): Pair<String, String> {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        return Pair(encodeToBase64Streaming(), mimeType)
    }

    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)

    options.inSampleSize = calculateImageInSampleSize(
        width = options.outWidth,
        height = options.outHeight,
        maxDimension = maxDimension,
        maxPixels = maxPixels
    )
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val normalizedBitmap = normalizeByExif(bitmap)

    return try {
        val byteArrayOutputStream = ByteArrayOutputStream()
        // 强制使用 JPEG 格式，因为很多提供商不支持 webp
        Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
            normalizedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, base64Stream)
        }
        Pair(byteArrayOutputStream.toString(Charsets.ISO_8859_1.name()), "image/jpeg")
    } finally {
        if (normalizedBitmap !== bitmap) {
            normalizedBitmap.recycle()
        }
        bitmap.recycle()
    }
}

private fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

private fun File.encodeToBase64Streaming(): String {
    val byteArrayOutputStream = ByteArrayOutputStream()
    Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
        inputStream().use { input ->
            input.copyTo(base64Stream, bufferSize = 8 * 1024)
        }
    }
    return byteArrayOutputStream.toString(Charsets.ISO_8859_1.name())
}

internal fun calculateImageInSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long
): Int {
    if (width <= 0 || height <= 0) return 1

    var inSampleSize = 1
    while (
        (height / inSampleSize) > maxDimension ||
        (width / inSampleSize) > maxDimension ||
        (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
    ) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIF/HEIC/AVIF 格式：ISO-BMFF 容器，"ftyp" box 位于字节 4..8，主品牌码位于 8..12
        // 新手机的 HDR HEIF 照片常用 heix/hevc/mif1/msf1 等品牌码，而非仅 heic，需全部识别
        if (bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
            when (bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)) {
                "heic", "heix", "heim", "heis",
                "hevc", "hevx", "hevm", "hevs",
                "mif1", "msf1", "heif",
                    -> return@runCatching "image/heic"

                "avif", "avis" -> return@runCatching "image/avif"
            }
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}
