package me.rerere.rikkahub.data.orbis.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.FaceDetector
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import me.rerere.rikkahub.data.model.Avatar
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val AVATAR_OUTPUT_SIZE_PX = 512
private const val AVATAR_INSPECT_MAX_EDGE_PX = 1024
private const val AVATAR_DECODE_MAX_EDGE_PX = 2048
private const val AVATAR_MIN_NORMALIZED_SPAN = 0.04
private const val AVATAR_MIN_SOURCE_EDGE_PX = 16
private const val AVATAR_MAX_READ_BYTES = 16 * 1024 * 1024

internal data class AvatarNormalizedBox(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) { "avatar_crop_invalid" }
        require(left in 0.0..1.0 && top in 0.0..1.0 && right in 0.0..1.0 && bottom in 0.0..1.0) { "avatar_crop_invalid" }
        require(right - left >= AVATAR_MIN_NORMALIZED_SPAN && bottom - top >= AVATAR_MIN_NORMALIZED_SPAN) { "avatar_crop_invalid" }
    }
}

internal data class AvatarCropRectPx(
    val left: Int,
    val top: Int,
    val size: Int,
    val normalized: AvatarNormalizedBox,
)

internal data class AvatarDetectedFace(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
    val confidence: Float,
)

internal data class AvatarGridInspectResult(
    val width: Int,
    val height: Int,
    val previewJpeg: ByteArray,
    val detectedFaces: List<AvatarDetectedFace>,
)

internal data class AvatarCroppedResult(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val crop: AvatarCropRectPx,
    val avatarJpeg: ByteArray,
    val previewCardJpeg: ByteArray,
)

/**
 * Pure-JVM square crop solver.
 * Expands the shorter side symmetrically around the requested box center into an exact 1:1 square
 * clamped strictly inside the image bounds so avatars never stretch or distort.
 */
internal fun computeSquareCropPixels(
    imgWidth: Int,
    imgHeight: Int,
    box: AvatarNormalizedBox?,
): AvatarCropRectPx {
    require(imgWidth >= AVATAR_MIN_SOURCE_EDGE_PX && imgHeight >= AVATAR_MIN_SOURCE_EDGE_PX) { "avatar_image_too_small" }
    val maxSquare = min(imgWidth, imgHeight)
    val left: Int
    val top: Int
    val size: Int
    if (box == null) {
        size = maxSquare
        left = (imgWidth - size) / 2
        top = (imgHeight - size) / 2
    } else {
        val bx0 = box.left * imgWidth
        val by0 = box.top * imgHeight
        val bx1 = box.right * imgWidth
        val by1 = box.bottom * imgHeight
        val bw = bx1 - bx0
        val bh = by1 - by0
        val cx = (bx0 + bx1) / 2.0
        val cy = (by0 + by1) / 2.0
        size = max(bw, bh).roundToInt().coerceIn(AVATAR_MIN_SOURCE_EDGE_PX, maxSquare)
        left = (cx - size / 2.0).roundToInt().coerceIn(0, imgWidth - size)
        top = (cy - size / 2.0).roundToInt().coerceIn(0, imgHeight - size)
    }
    val normLeft = (left.toDouble() / imgWidth).coerceIn(0.0, 1.0)
    val normTop = (top.toDouble() / imgHeight).coerceIn(0.0, 1.0)
    val normRight = ((left + size).toDouble() / imgWidth).coerceIn(0.0, 1.0)
    val normBottom = ((top + size).toDouble() / imgHeight).coerceIn(0.0, 1.0)
    return AvatarCropRectPx(
        left = left,
        top = top,
        size = size,
        normalized = AvatarNormalizedBox(normLeft, normTop, normRight, normBottom),
    )
}

internal object OrbisAvatarImageProcessor {

    fun renderInspectGridOverlay(sourceBytes: ByteArray): AvatarGridInspectResult {
        val decoded = decodeUprightBitmap(sourceBytes, AVATAR_INSPECT_MAX_EDGE_PX)
        try {
            val faces = detectFacesNormalized(decoded)
            val canvasBitmap = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(canvasBitmap)
                canvas.drawBitmap(decoded, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                drawRulerGridOverlay(canvas, decoded.width, decoded.height, faces)
                return AvatarGridInspectResult(
                    width = decoded.width,
                    height = decoded.height,
                    previewJpeg = encodeJpeg(canvasBitmap, 88),
                    detectedFaces = faces,
                )
            } finally {
                canvasBitmap.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    fun cropAvatarSquare(sourceBytes: ByteArray, box: AvatarNormalizedBox?): AvatarCroppedResult {
        val decoded = decodeUprightBitmap(sourceBytes, AVATAR_DECODE_MAX_EDGE_PX)
        try {
            val crop = computeSquareCropPixels(decoded.width, decoded.height, box)
            val avatarBitmap = Bitmap.createBitmap(AVATAR_OUTPUT_SIZE_PX, AVATAR_OUTPUT_SIZE_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(avatarBitmap)
                canvas.drawColor(Color.WHITE)
                val srcRect = Rect(crop.left, crop.top, crop.left + crop.size, crop.top + crop.size)
                val dstRect = Rect(0, 0, AVATAR_OUTPUT_SIZE_PX, AVATAR_OUTPUT_SIZE_PX)
                canvas.drawBitmap(decoded, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                val avatarJpeg = encodeJpeg(avatarBitmap, 92)
                val previewCardJpeg = renderAvatarPreviewCard(avatarBitmap, "裁切预览 · 圆形 / 圆角")
                return AvatarCroppedResult(
                    sourceWidth = decoded.width,
                    sourceHeight = decoded.height,
                    crop = crop,
                    avatarJpeg = avatarJpeg,
                    previewCardJpeg = previewCardJpeg,
                )
            } finally {
                avatarBitmap.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    fun renderCurrentAvatarPreview(
        context: Context,
        avatar: Avatar,
        fallbackName: String,
        label: String,
    ): ByteArray? = runCatching {
        val squareBitmap = when (avatar) {
            is Avatar.Image -> {
                val bytes = readLocalAvatarBytes(context, avatar.url) ?: return null
                val decoded = decodeUprightBitmap(bytes, AVATAR_OUTPUT_SIZE_PX * 2)
                try {
                    val crop = computeSquareCropPixels(decoded.width, decoded.height, null)
                    Bitmap.createBitmap(AVATAR_OUTPUT_SIZE_PX, AVATAR_OUTPUT_SIZE_PX, Bitmap.Config.ARGB_8888).also { dst ->
                        val c = Canvas(dst)
                        c.drawColor(Color.WHITE)
                        c.drawBitmap(
                            decoded,
                            Rect(crop.left, crop.top, crop.left + crop.size, crop.top + crop.size),
                            Rect(0, 0, AVATAR_OUTPUT_SIZE_PX, AVATAR_OUTPUT_SIZE_PX),
                            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
                        )
                    }
                } finally {
                    decoded.recycle()
                }
            }
            is Avatar.Emoji -> renderGlyphAvatarBitmap(avatar.content.ifBlank { "✦" })
            is Avatar.Dummy -> renderGlyphAvatarBitmap(fallbackName.trim().take(1).ifBlank { "?" })
        }
        try {
            renderAvatarPreviewCard(squareBitmap, label)
        } finally {
            squareBitmap.recycle()
        }
    }.getOrNull()

    fun renderAvatarBytesPreviewCard(avatarJpegBytes: ByteArray, label: String): ByteArray? = runCatching {
        val decoded = decodeUprightBitmap(avatarJpegBytes, AVATAR_OUTPUT_SIZE_PX)
        try {
            renderAvatarPreviewCard(decoded, label)
        } finally {
            decoded.recycle()
        }
    }.getOrNull()

    private fun readLocalAvatarBytes(context: Context, url: String): ByteArray? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        // Strictly offline local reads only: never fetch remote URLs inside status inspection.
        if (scheme == "http" || scheme == "https") return null
        return when (scheme) {
            null, "" -> {
                val file = File(trimmed)
                if (file.isFile && file.length() in 1..AVATAR_MAX_READ_BYTES) file.readBytes() else null
            }
            "file" -> {
                val path = parsed.path ?: return null
                val file = File(path)
                if (file.isFile && file.length() in 1..AVATAR_MAX_READ_BYTES) file.readBytes() else null
            }
            "content" -> {
                context.contentResolver.openInputStream(parsed)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > AVATAR_MAX_READ_BYTES) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray().takeIf { it.isNotEmpty() }
                }
            }
            else -> null
        }
    }

    private fun renderGlyphAvatarBitmap(glyph: String): Bitmap {
        val bmp = Bitmap.createBitmap(AVATAR_OUTPUT_SIZE_PX, AVATAR_OUTPUT_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(241, 232, 220))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(66, 54, 45)
            textSize = AVATAR_OUTPUT_SIZE_PX * 0.44f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        val fm = textPaint.fontMetrics
        val baseline = AVATAR_OUTPUT_SIZE_PX / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(glyph, AVATAR_OUTPUT_SIZE_PX / 2f, baseline, textPaint)
        return bmp
    }

    private fun renderAvatarPreviewCard(avatarBitmap: Bitmap, label: String): ByteArray {
        val cardW = 540
        val cardH = 300
        val card = Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(card)
            canvas.drawColor(Color.rgb(246, 241, 234))

            val slotSize = 186f
            val topY = 38f
            val leftCenterX = 148f
            val rightCenterX = 392f

            // Circular chat avatar preview
            val circleRect = RectF(leftCenterX - slotSize / 2f, topY, leftCenterX + slotSize / 2f, topY + slotSize)
            canvas.save()
            val circlePath = Path().apply { addOval(circleRect, Path.Direction.CW) }
            canvas.clipPath(circlePath)
            canvas.drawBitmap(avatarBitmap, null, circleRect, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            canvas.restore()
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                color = Color.argb(72, 90, 74, 58)
            }
            canvas.drawOval(circleRect, borderPaint)

            // Rounded-square preview
            val sqRect = RectF(rightCenterX - slotSize / 2f, topY, rightCenterX + slotSize / 2f, topY + slotSize)
            val corner = 30f
            canvas.save()
            val sqPath = Path().apply { addRoundRect(sqRect, corner, corner, Path.Direction.CW) }
            canvas.clipPath(sqPath)
            canvas.drawBitmap(avatarBitmap, null, sqRect, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            canvas.restore()
            canvas.drawRoundRect(sqRect, corner, corner, borderPaint)

            val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(92, 79, 68)
                textSize = 21f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            canvas.drawText("圆形预览", leftCenterX, topY + slotSize + 28f, captionPaint)
            canvas.drawText("方角预览", rightCenterX, topY + slotSize + 28f, captionPaint)

            val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(62, 52, 43)
                textSize = 22f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            canvas.drawText(label.take(36), cardW / 2f, cardH - 16f, footerPaint)
            return encodeJpeg(card, 90)
        } finally {
            card.recycle()
        }
    }

    private fun drawRulerGridOverlay(
        canvas: Canvas,
        width: Int,
        height: Int,
        faces: List<AvatarDetectedFace>,
    ) {
        val minEdge = min(width, height).toFloat()
        val shadowLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(135, 0, 0, 0)
            strokeWidth = (minEdge * 0.0042f).coerceIn(2f, 4.5f)
            style = Paint.Style.STROKE
        }
        val brightLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 255, 255, 255)
            strokeWidth = (minEdge * 0.002f).coerceIn(1f, 2.2f)
            style = Paint.Style.STROKE
        }
        val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 20, 18, 16)
            style = Paint.Style.FILL
        }
        val textSize = (minEdge * 0.028f).coerceIn(13f, 24f)
        val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        for (step in 1..9) {
            val frac = step / 10f
            val x = width * frac
            val y = height * frac
            canvas.drawLine(x, 0f, x, height.toFloat(), shadowLine)
            canvas.drawLine(x, 0f, x, height.toFloat(), brightLine)
            canvas.drawLine(0f, y, width.toFloat(), y, shadowLine)
            canvas.drawLine(0f, y, width.toFloat(), y, brightLine)

            val label = String.format(Locale.US, "%.1f", frac)
            val padX = textSize * 0.95f
            val padY = textSize * 0.72f
            // Top axis label
            val topBox = RectF(x - padX, 4f, x + padX, 4f + padY * 2f)
            canvas.drawRoundRect(topBox, 6f, 6f, labelBg)
            canvas.drawText(label, x, topBox.centerY() + textSize * 0.34f, labelText)
            // Left axis label
            val leftBox = RectF(4f, y - padY, 4f + padX * 2f, y + padY)
            canvas.drawRoundRect(leftBox, 6f, 6f, labelBg)
            canvas.drawText(label, leftBox.centerX(), y + textSize * 0.34f, labelText)
        }

        if (faces.isNotEmpty()) {
            val faceShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(180, 0, 0, 0)
                style = Paint.Style.STROKE
                strokeWidth = (minEdge * 0.006f).coerceIn(3f, 6f)
            }
            val faceStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 204, 77)
                style = Paint.Style.STROKE
                strokeWidth = (minEdge * 0.0035f).coerceIn(2f, 4f)
                pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
            }
            val faceBadgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(210, 212, 146, 30)
                style = Paint.Style.FILL
            }
            faces.forEachIndexed { idx, face ->
                val rect = RectF(
                    (face.left * width).toFloat(),
                    (face.top * height).toFloat(),
                    (face.right * width).toFloat(),
                    (face.bottom * height).toFloat(),
                )
                canvas.drawRect(rect, faceShadow)
                canvas.drawRect(rect, faceStroke)
                val tag = "F${idx + 1}"
                val tagRect = RectF(
                    rect.left.coerceIn(4f, max(4f, width - textSize * 2.4f)),
                    (rect.top - textSize * 1.4f).coerceAtLeast(4f),
                    (rect.left + textSize * 2.2f).coerceAtMost(width - 4f),
                    (rect.top).coerceAtLeast(4f + textSize * 1.4f),
                )
                canvas.drawRoundRect(tagRect, 6f, 6f, faceBadgeBg)
                canvas.drawText(tag, tagRect.centerX(), tagRect.centerY() + textSize * 0.34f, labelText)
            }
        }
    }

    private fun detectFacesNormalized(bitmap: Bitmap): List<AvatarDetectedFace> = runCatching {
        val maxDim = 640
        val scale = min(1f, maxDim.toFloat() / max(bitmap.width, bitmap.height).toFloat())
        // FaceDetector requires RGB_565 and even width.
        val rawW = max(2, (bitmap.width * scale).roundToInt())
        val w = if (rawW % 2 == 0) rawW else rawW - 1
        val h = max(2, (bitmap.height * scale).roundToInt())
        val rgb565 = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        try {
            val c = Canvas(rgb565)
            c.drawBitmap(bitmap, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            val maxFaces = 5
            val results = arrayOfNulls<FaceDetector.Face>(maxFaces)
            val count = FaceDetector(w, h, maxFaces).findFaces(rgb565, results)
            val list = mutableListOf<AvatarDetectedFace>()
            for (i in 0 until count) {
                val f = results[i] ?: continue
                if (f.confidence() < 0.3f) continue
                val mid = PointF()
                f.getMidPoint(mid)
                val eyeDist = f.eyesDistance()
                if (eyeDist <= 1f) continue
                // Estimate comfortable head+shoulders square box from eye midpoint & inter-ocular distance.
                val halfW = eyeDist * 1.45f
                val topPad = eyeDist * 1.35f
                val bottomPad = eyeDist * 1.95f
                val l = ((mid.x - halfW) / w).toDouble().coerceIn(0.0, 1.0)
                val t = ((mid.y - topPad) / h).toDouble().coerceIn(0.0, 1.0)
                val r = ((mid.x + halfW) / w).toDouble().coerceIn(0.0, 1.0)
                val b = ((mid.y + bottomPad) / h).toDouble().coerceIn(0.0, 1.0)
                if (r - l >= AVATAR_MIN_NORMALIZED_SPAN && b - t >= AVATAR_MIN_NORMALIZED_SPAN) {
                    list.add(AvatarDetectedFace(l, t, r, b, f.confidence()))
                }
            }
            list.sortedBy { it.left }
        } finally {
            rgb565.recycle()
        }
    }.getOrDefault(emptyList())

    private fun decodeUprightBitmap(bytes: ByteArray, maxEdgePx: Int): Bitmap {
        require(bytes.isNotEmpty() && bytes.size <= AVATAR_MAX_READ_BYTES) { "avatar_image_invalid" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "avatar_image_invalid" }
        var sample = 1
        while (bounds.outWidth / sample > maxEdgePx * 2 || bounds.outHeight / sample > maxEdgePx * 2) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: error("avatar_image_invalid")

        val orientation = runCatching {
            ExifInterface(bytes.inputStream()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
        }
        val oriented = if (!matrix.isIdentity) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        val longest = max(oriented.width, oriented.height)
        if (longest <= maxEdgePx) return oriented
        val scale = maxEdgePx.toFloat() / longest.toFloat()
        val dstW = max(1, (oriented.width * scale).roundToInt())
        val dstH = max(1, (oriented.height * scale).roundToInt())
        return Bitmap.createScaledBitmap(oriented, dstW, dstH, true).also {
            if (it !== oriented) oriented.recycle()
        }
    }

    private fun encodeJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "avatar_encode_failed" }
        return out.toByteArray()
    }
}
