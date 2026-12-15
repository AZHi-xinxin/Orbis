package me.rerere.document

import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import java.io.File
import kotlin.math.max
import kotlin.math.min

data class PdfPageSummary(
    val pageNumber: Int,
    val widthPt: Float,
    val heightPt: Float,
    val textChars: Int,
    val hasText: Boolean,
)

data class PdfDocumentInfo(
    val pageCount: Int,
    val encrypted: Boolean,
    val title: String,
    val author: String,
    val subject: String,
    val pages: List<PdfPageSummary>,
    val scannedPageCount: Int,
)

data class PdfRenderedPage(
    val pageNumber: Int,
    val widthPx: Int,
    val heightPx: Int,
    val scale: Float,
    val mimeType: String,
    val bytes: ByteArray,
)

data class PdfPageContent(
    val pageNumber: Int,
    val widthPt: Float,
    val heightPt: Float,
    val text: String,
    val textTruncated: Boolean,
    val renderedImage: PdfRenderedPage?,
    val renderSkippedReason: String?,
)

object PdfParser {
    private const val AUTO_SPARSE_TEXT_THRESHOLD = 40
    private const val DEFAULT_MAX_TEXT_CHARS = 8_000
    private const val DEFAULT_MAX_IMAGE_EDGE_PX = 2_048
    private const val DEFAULT_MAX_IMAGE_BYTES = 1_536 * 1024
    private const val DEFAULT_MAX_RENDERED_PAGES = 4

    fun hasPdfSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 5) return false
        val scanLimit = min(bytes.size - 5, 1024)
        for (i in 0..scanLimit) {
            if (bytes[i] == '%'.code.toByte() &&
                bytes[i + 1] == 'P'.code.toByte() &&
                bytes[i + 2] == 'D'.code.toByte() &&
                bytes[i + 3] == 'F'.code.toByte() &&
                bytes[i + 4] == '-'.code.toByte()
            ) {
                return true
            }
        }
        return false
    }

    fun parserPdf(file: File): String {
        val document = Document.openDocument(file.absolutePath)
        try {
            if (document.needsPassword()) {
                return "[此 PDF 已加密，需要密码才能读取]"
            }
            val pages = document.countPages()
            val result = StringBuilder()
            for (i in 0 until pages) {
                val page = document.loadPage(i)
                try {
                    val stext = page.toStructuredText()
                    try {
                        result.append("---")
                        result.append("Page ${i + 1}:\n")
                        result.append(stext.asText())
                        result.appendLine()
                    } finally {
                        stext.destroy()
                    }
                } finally {
                    page.destroy()
                }
            }
            return result.toString()
        } finally {
            document.destroy()
        }
    }

    fun inspectBytes(bytes: ByteArray, maxSummaryPages: Int = 100): PdfDocumentInfo {
        require(hasPdfSignature(bytes)) { "pdf_invalid_document" }
        val document = Document.openDocument(bytes, "application/pdf")
        try {
            if (document.needsPassword()) {
                return PdfDocumentInfo(
                    pageCount = 0,
                    encrypted = true,
                    title = "",
                    author = "",
                    subject = "",
                    pages = emptyList(),
                    scannedPageCount = 0,
                )
            }
            val totalPages = document.countPages().coerceAtLeast(0)
            val title = runCatching { document.getMetaData(Document.META_INFO_TITLE).orEmpty().trim() }.getOrDefault("")
            val author = runCatching { document.getMetaData(Document.META_INFO_AUTHOR).orEmpty().trim() }.getOrDefault("")
            val subject = runCatching { document.getMetaData(Document.META_INFO_SUBJECT).orEmpty().trim() }.getOrDefault("")
            val inspectCount = min(totalPages, maxSummaryPages.coerceIn(1, 200))
            val summaries = ArrayList<PdfPageSummary>(inspectCount)
            var scannedCount = 0
            for (i in 0 until inspectCount) {
                val page = document.loadPage(i)
                try {
                    val bounds = page.bounds
                    val widthPt = max(0f, bounds.x1 - bounds.x0)
                    val heightPt = max(0f, bounds.y1 - bounds.y0)
                    val stext = page.toStructuredText()
                    val textChars = try {
                        countMeaningfulChars(stext.asText().orEmpty())
                    } finally {
                        stext.destroy()
                    }
                    val hasText = textChars >= AUTO_SPARSE_TEXT_THRESHOLD
                    if (!hasText) scannedCount++
                    summaries += PdfPageSummary(
                        pageNumber = i + 1,
                        widthPt = widthPt,
                        heightPt = heightPt,
                        textChars = textChars,
                        hasText = hasText,
                    )
                } finally {
                    page.destroy()
                }
            }
            return PdfDocumentInfo(
                pageCount = totalPages,
                encrypted = false,
                title = title,
                author = author,
                subject = subject,
                pages = summaries,
                scannedPageCount = scannedCount,
            )
        } finally {
            document.destroy()
        }
    }

    fun readPagesBytes(
        bytes: ByteArray,
        startPage: Int,
        endPage: Int,
        mode: String = "auto",
        renderScale: Float = 2.5f,
        allowImages: Boolean = true,
        maxTextCharsPerPage: Int = DEFAULT_MAX_TEXT_CHARS,
        maxImageEdgePx: Int = DEFAULT_MAX_IMAGE_EDGE_PX,
        maxImageBytes: Int = DEFAULT_MAX_IMAGE_BYTES,
        maxRenderedPages: Int = DEFAULT_MAX_RENDERED_PAGES,
    ): List<PdfPageContent> {
        require(hasPdfSignature(bytes)) { "pdf_invalid_document" }
        val document = Document.openDocument(bytes, "application/pdf")
        try {
            require(!document.needsPassword()) { "pdf_encrypted_not_supported" }
            val totalPages = document.countPages()
            require(totalPages > 0 && startPage in 1..totalPages && endPage in startPage..totalPages) {
                "pdf_page_out_of_range"
            }
            val safeScale = renderScale.coerceIn(1.0f, 3.2f)
            val safeTextCap = maxTextCharsPerPage.coerceIn(256, 32_000)
            val safeEdgeCap = maxImageEdgePx.coerceIn(512, 3_072)
            val safeBytesCap = maxImageBytes.coerceIn(128 * 1024, 3 * 1024 * 1024)
            val safeRenderCap = maxRenderedPages.coerceIn(0, 6)

            var renderedCount = 0
            val out = ArrayList<PdfPageContent>(endPage - startPage + 1)
            for (pageNum in startPage..endPage) {
                val page = document.loadPage(pageNum - 1)
                try {
                    val bounds = page.bounds
                    val widthPt = max(1f, bounds.x1 - bounds.x0)
                    val heightPt = max(1f, bounds.y1 - bounds.y0)
                    val stext = page.toStructuredText()
                    val rawText = try {
                        stext.asText().orEmpty().trim()
                    } finally {
                        stext.destroy()
                    }
                    val truncated = rawText.length > safeTextCap
                    val text = if (truncated) rawText.take(safeTextCap) else rawText
                    val meaningfulChars = countMeaningfulChars(rawText)

                    val wantsRender = when (mode) {
                        "image" -> true
                        "text" -> false
                        else -> meaningfulChars < AUTO_SPARSE_TEXT_THRESHOLD
                    }

                    var rendered: PdfRenderedPage? = null
                    var skipReason: String? = null
                    if (wantsRender) {
                        when {
                            !allowImages -> skipReason = "model_no_vision"
                            renderedCount >= safeRenderCap -> skipReason = "render_page_limit_reached"
                            else -> {
                                rendered = renderPageToJpeg(
                                    page = page,
                                    pageNumber = pageNum,
                                    widthPt = widthPt,
                                    heightPt = heightPt,
                                    requestedScale = safeScale,
                                    maxEdgePx = safeEdgeCap,
                                    maxBytes = safeBytesCap,
                                )
                                if (rendered != null) {
                                    renderedCount++
                                } else {
                                    skipReason = "render_failed"
                                }
                            }
                        }
                    }

                    out += PdfPageContent(
                        pageNumber = pageNum,
                        widthPt = widthPt,
                        heightPt = heightPt,
                        text = text,
                        textTruncated = truncated,
                        renderedImage = rendered,
                        renderSkippedReason = skipReason,
                    )
                } finally {
                    page.destroy()
                }
            }
            return out
        } finally {
            document.destroy()
        }
    }

    private fun renderPageToJpeg(
        page: com.artifex.mupdf.fitz.Page,
        pageNumber: Int,
        widthPt: Float,
        heightPt: Float,
        requestedScale: Float,
        maxEdgePx: Int,
        maxBytes: Int,
    ): PdfRenderedPage? {
        val maxSidePt = max(widthPt, heightPt).coerceAtLeast(1f)
        var effectiveScale = min(requestedScale, maxEdgePx.toFloat() / maxSidePt).coerceAtLeast(0.5f)
        val attempts = listOf(
            effectiveScale to 86,
            min(effectiveScale, 1.8f) to 76,
            min(effectiveScale, 1.25f) to 68,
        )
        for ((scale, quality) in attempts) {
            val pixmap = page.toPixmap(Matrix(scale, scale), ColorSpace.DeviceRGB, false)
            try {
                val widthPx = pixmap.width
                val heightPx = pixmap.height
                val buffer = pixmap.asJPEG(quality, false)
                try {
                    val jpegBytes = buffer.asByteArray()
                    if (jpegBytes.isNotEmpty() && jpegBytes.size <= maxBytes) {
                        return PdfRenderedPage(
                            pageNumber = pageNumber,
                            widthPx = widthPx,
                            heightPx = heightPx,
                            scale = scale,
                            mimeType = "image/jpeg",
                            bytes = jpegBytes,
                        )
                    }
                } finally {
                    buffer.destroy()
                }
            } finally {
                pixmap.destroy()
            }
        }
        return null
    }

    fun countMeaningfulChars(text: String): Int = text.count { !it.isWhitespace() }
}
