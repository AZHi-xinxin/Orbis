package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.PdfDocumentInfo
import me.rerere.document.PdfPageContent
import me.rerere.document.PdfParser
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import kotlin.uuid.Uuid

internal const val ORBIS_PDF_READ_TOOL = "orbis_pdf_read"

internal object OrbisPdfReadLimits {
    const val MAX_PDF_BYTES = 64 * 1024 * 1024
    const val MAX_TEXT_PAGES_PER_CALL = 10
    const val MAX_IMAGE_PAGES_PER_CALL = 4
    const val DEFAULT_SCALE = 2.5f
    const val MIN_SCALE = 1.0f
    const val MAX_SCALE = 3.2f
    const val MAX_TEXT_CHARS_PER_PAGE = 8_000
    const val MAX_IMAGE_EDGE_PX = 2_048
    const val MAX_IMAGE_BYTES = 1_536 * 1024
    const val MAX_JSON_BYTES = 96 * 1024
}

internal class PdfReadException(val code: String) : IllegalStateException(code)

internal fun pdfAttachmentReference(messageId: Uuid, partIndex: Int): String = "pdf:$messageId:$partIndex"

internal fun isPdfDocumentPart(fileName: String, mime: String): Boolean {
    val cleanMime = mime.substringBefore(';').trim().lowercase()
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return cleanMime == "application/pdf" || ext == "pdf"
}

internal data class BoundPdfAttachment(
    val reference: String,
    val messageId: Uuid,
    val partIndex: Int,
    val document: UIMessagePart.Document,
)

internal data class PdfAttachmentScope(
    val assistantId: Uuid,
    val conversationId: Uuid,
    val lastUserId: Uuid?,
    val attachments: List<BoundPdfAttachment>,
) {
    fun verify(conversation: Conversation?): List<BoundPdfAttachment> {
        pdfCheck(conversation?.id == conversationId && conversation.assistantId == assistantId, "pdf_conversation_changed")
        val live = checkNotNull(conversation)
        pdfCheck(live.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id == lastUserId, "pdf_branch_changed")
        attachments.forEach { bound ->
            val message = live.currentMessages.singleOrNull { it.id == bound.messageId }
            pdfCheck(
                message != null && message.role == MessageRole.USER && message.orbisEvent == null && !message.isSynthetic &&
                    message.parts.getOrNull(bound.partIndex) == bound.document,
                "pdf_attachment_changed",
            )
        }
        return attachments
    }

    companion object {
        fun capture(
            assistantId: Uuid,
            conversationId: Uuid,
            sourceMessageIds: Set<Uuid>,
            conversation: Conversation,
        ): PdfAttachmentScope {
            require(conversation.id == conversationId && conversation.assistantId == assistantId) { "pdf_conversation_changed" }
            val source = conversation.currentMessages.filter { it.id in sourceMessageIds }
            val attachments = source
                .filter { it.role == MessageRole.USER && it.orbisEvent == null && !it.isSynthetic }
                .flatMap { message ->
                    message.parts.mapIndexedNotNull { index, part ->
                        (part as? UIMessagePart.Document)
                            ?.takeIf { isPdfDocumentPart(it.fileName, it.mime) }
                            ?.let { BoundPdfAttachment(pdfAttachmentReference(message.id, index), message.id, index, it) }
                    }
                }
            return PdfAttachmentScope(
                assistantId = assistantId,
                conversationId = conversationId,
                lastUserId = conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id,
                attachments = attachments,
            )
        }
    }
}

internal interface OrbisPdfEngine {
    fun inspect(bytes: ByteArray): PdfDocumentInfo
    fun readPages(
        bytes: ByteArray,
        startPage: Int,
        endPage: Int,
        mode: String,
        renderScale: Float,
        allowImages: Boolean,
    ): List<PdfPageContent>
}

internal object MuPdfNativeEngine : OrbisPdfEngine {
    override fun inspect(bytes: ByteArray): PdfDocumentInfo = PdfParser.inspectBytes(bytes)

    override fun readPages(
        bytes: ByteArray,
        startPage: Int,
        endPage: Int,
        mode: String,
        renderScale: Float,
        allowImages: Boolean,
    ): List<PdfPageContent> = PdfParser.readPagesBytes(
        bytes = bytes,
        startPage = startPage,
        endPage = endPage,
        mode = mode,
        renderScale = renderScale,
        allowImages = allowImages,
        maxTextCharsPerPage = OrbisPdfReadLimits.MAX_TEXT_CHARS_PER_PAGE,
        maxImageEdgePx = OrbisPdfReadLimits.MAX_IMAGE_EDGE_PX,
        maxImageBytes = OrbisPdfReadLimits.MAX_IMAGE_BYTES,
        maxRenderedPages = OrbisPdfReadLimits.MAX_IMAGE_PAGES_PER_CALL,
    )
}

internal suspend fun createOrbisPdfReadTool(
    assistantId: Uuid,
    conversationId: Uuid?,
    sourceMessageIds: Set<Uuid>?,
    modelSupportsImages: Boolean,
    hasWorkspace: Boolean,
    readConversation: suspend () -> Conversation?,
    readChatPdfBytes: suspend (UIMessagePart.Document) -> ByteArray,
    readWorkspacePdfBytes: (suspend (String) -> ByteArray)?,
    engine: OrbisPdfEngine = MuPdfNativeEngine,
): Tool? {
    val scope = if (conversationId != null && sourceMessageIds != null) {
        readConversation()?.let { PdfAttachmentScope.capture(assistantId, conversationId, sourceMessageIds, it) }
    } else null
    val hasChatPdfs = scope != null && scope.attachments.isNotEmpty()
    if (!hasChatPdfs && !hasWorkspace) return null

    return Tool(
        name = ORBIS_PDF_READ_TOOL,
        description = "内置原生 MuPDF 只读工具，支持读取当前对话里的 PDF 附件（pdf_ref）或已绑定工作区 /workspace、/upload 里的 PDF（path）。" +
            "action=list_pdfs 列出当前对话 PDF；action=info 查看总页数、元信息及每页是否有内嵌文字层（识别扫描件）；" +
            "action=read_pages 分页读取（1-based start_page..end_page）。mode 默认 auto：有文字页直接抽字，无文字/扫描页自动按高清倍率（scale 默认 2.5，范围 1.0..3.2）渲染页面图片给视觉模型看；" +
            "也可用 mode=text 只抽字或 mode=image 强制渲染高清页图（如表格/化验单/插图，单次最多渲染 4 页、文字最多 10 页）。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf("list_pdfs", "info", "read_pages").map(::JsonPrimitive)))
                    })
                    put("pdf_ref", buildJsonObject {
                        put("type", "string")
                        put("description", "当前对话 PDF 引用（来自 list_pdfs 或附件 pdf_ref）；与 path 二选一")
                    })
                    put("path", buildJsonObject {
                        put("type", "string")
                        put("description", "工作区绝对路径（仅允许 /workspace/... 或 /upload/...）；与 pdf_ref 二选一")
                    })
                    put("start_page", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("description", "起始页码（从 1 开始，默认 1）")
                    })
                    put("end_page", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("description", "结束页码（含该页；文字模式单次最多 10 页，图片渲染单次最多 4 页）")
                    })
                    put("mode", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf("auto", "text", "image").map(::JsonPrimitive)))
                        put("description", "auto（默认：有字抽字、扫描页自动渲染图）/ text（仅抽文字）/ image（强制高清渲染图）")
                    })
                    put("scale", buildJsonObject {
                        put("type", "number")
                        put("minimum", OrbisPdfReadLimits.MIN_SCALE.toDouble())
                        put("maximum", OrbisPdfReadLimits.MAX_SCALE.toDouble())
                        put("description", "页面渲染清晰度倍率（默认 2.5，范围 1.0..3.2，化验单/小字表格可用 2.8..3.2）")
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("description", "list_pdfs 分页偏移")
                    })
                },
                required = listOf("action"),
            )
        },
        needsApproval = { false },
        execute = { arguments ->
            executeOrbisPdfRead(
                arguments = arguments,
                scope = scope,
                modelSupportsImages = modelSupportsImages,
                readConversation = readConversation,
                readChatPdfBytes = readChatPdfBytes,
                readWorkspacePdfBytes = readWorkspacePdfBytes,
                engine = engine,
            )
        },
    )
}

internal suspend fun executeOrbisPdfRead(
    arguments: kotlinx.serialization.json.JsonElement,
    scope: PdfAttachmentScope?,
    modelSupportsImages: Boolean,
    readConversation: suspend () -> Conversation?,
    readChatPdfBytes: suspend (UIMessagePart.Document) -> ByteArray,
    readWorkspacePdfBytes: (suspend (String) -> ByteArray)?,
    engine: OrbisPdfEngine,
): List<UIMessagePart> {
    val allowedKeys = setOf("action", "pdf_ref", "path", "start_page", "end_page", "mode", "scale", "offset")
    return try {
        val args = arguments as? JsonObject ?: throw PdfReadException("pdf_invalid_parameters")
        pdfCheck(args.keys.all { it in allowedKeys }, "pdf_invalid_parameters")
        val action = args.optString("action") ?: throw PdfReadException("pdf_invalid_parameters")

        if (action == "list_pdfs") {
            val offset = args.optInt("offset", 0, 0..10_000)
            val available = scope?.verify(readConversation()).orEmpty()
            pdfCheck(offset <= available.size, "pdf_invalid_parameters")
            val page = available.drop(offset).take(20)
            val nextOffset = (offset + page.size).takeIf { it < available.size }
            val result = pdfResult {
                put("pdfs", JsonArray(page.map { bound ->
                    buildJsonObject {
                        put("pdf_ref", bound.reference)
                        put("name", bound.document.fileName.take(512))
                        put("message_id", bound.messageId.toString())
                    }
                }))
                put("total_pdfs", available.size)
                put("next_offset", nextOffset?.let(::JsonPrimitive) ?: JsonNull)
            }
            return listOf(UIMessagePart.Text(result.toString()))
        }

        pdfCheck(action == "info" || action == "read_pages", "pdf_invalid_parameters")
        val pdfRef = args.optString("pdf_ref")
        val path = args.optString("path")
        pdfCheck((pdfRef != null) xor (path != null), "pdf_source_ambiguous")

        val sourceLabel: String
        val bytes: ByteArray = if (pdfRef != null) {
            val currentScope = scope ?: throw PdfReadException("pdf_reference_not_available")
            val available = currentScope.verify(readConversation())
            val selected = available.singleOrNull { it.reference == pdfRef }
                ?: throw PdfReadException("pdf_reference_not_available")
            sourceLabel = selected.document.fileName.take(512)
            withContext(Dispatchers.IO) { readChatPdfBytes(selected.document) }
        } else {
            val safePath = validateWorkspacePdfPath(path!!)
            val reader = readWorkspacePdfBytes ?: throw PdfReadException("pdf_workspace_unavailable")
            sourceLabel = safePath
            withContext(Dispatchers.IO) {
                try {
                    reader(safePath)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: PdfReadException) {
                    throw e
                } catch (e: Exception) {
                    throw mapWorkspacePdfError(e)
                }
            }
        }

        pdfCheck(bytes.isNotEmpty() && bytes.size <= OrbisPdfReadLimits.MAX_PDF_BYTES, "pdf_file_too_large")
        pdfCheck(PdfParser.hasPdfSignature(bytes), "pdf_invalid_document")

        val imageParts = mutableListOf<UIMessagePart>()
        val result = withContext(Dispatchers.IO) {
            if (action == "info") {
                val info = try {
                    engine.inspect(bytes)
                } catch (e: IllegalArgumentException) {
                    throw PdfReadException(e.message?.takeIf { it.startsWith("pdf_") } ?: "pdf_invalid_document")
                }
                pdfResult {
                    put("source", sourceLabel)
                    put("page_count", info.pageCount)
                    put("encrypted", info.encrypted)
                    put("title", info.title.take(300))
                    put("author", info.author.take(200))
                    put("subject", info.subject.take(300))
                    put("scanned_page_count", info.scannedPageCount)
                    put("pages_summarized", info.pages.size)
                    put("model_supports_images", modelSupportsImages)
                    put("pages", JsonArray(info.pages.map { page ->
                        buildJsonObject {
                            put("page", page.pageNumber)
                            put("width_pt", page.widthPt.toInt())
                            put("height_pt", page.heightPt.toInt())
                            put("text_chars", page.textChars)
                            put("has_text", page.hasText)
                        }
                    }))
                }
            } else {
                val mode = args.optString("mode") ?: "auto"
                pdfCheck(mode in setOf("auto", "text", "image"), "pdf_invalid_parameters")
                val scale = args.optFloat("scale", OrbisPdfReadLimits.DEFAULT_SCALE, OrbisPdfReadLimits.MIN_SCALE..OrbisPdfReadLimits.MAX_SCALE)
                val info = try {
                    engine.inspect(bytes)
                } catch (e: IllegalArgumentException) {
                    throw PdfReadException(e.message?.takeIf { it.startsWith("pdf_") } ?: "pdf_invalid_document")
                }
                pdfCheck(!info.encrypted, "pdf_encrypted_not_supported")
                pdfCheck(info.pageCount > 0, "pdf_invalid_document")

                val startPage = args.optInt("start_page", 1, 1..info.pageCount)
                val maxSpan = if (mode == "image") OrbisPdfReadLimits.MAX_IMAGE_PAGES_PER_CALL else OrbisPdfReadLimits.MAX_TEXT_PAGES_PER_CALL
                val defaultEnd = minOf(info.pageCount, startPage + (if (mode == "image") 1 else 2))
                val requestedEnd = args.optInt("end_page", defaultEnd, startPage..info.pageCount)
                pdfCheck(requestedEnd - startPage + 1 <= maxSpan, "pdf_page_batch_too_large")

                val pageContents = try {
                    engine.readPages(
                        bytes = bytes,
                        startPage = startPage,
                        endPage = requestedEnd,
                        mode = mode,
                        renderScale = scale,
                        allowImages = modelSupportsImages,
                    )
                } catch (e: IllegalArgumentException) {
                    throw PdfReadException(e.message?.takeIf { it.startsWith("pdf_") } ?: "pdf_read_failed")
                }

                var imageOrdinal = 0
                val pagesJson = JsonArray(pageContents.map { item ->
                    val rendered = item.renderedImage
                    val assignedIndex = if (rendered != null) {
                        imageOrdinal++
                        imageParts += UIMessagePart.Image(
                            url = "data:${rendered.mimeType};base64,${Base64.getEncoder().encodeToString(rendered.bytes)}",
                        )
                        imageOrdinal
                    } else null
                    buildJsonObject {
                        put("page", item.pageNumber)
                        put("width_pt", item.widthPt.toInt())
                        put("height_pt", item.heightPt.toInt())
                        put("text", item.text)
                        put("text_truncated", item.textTruncated)
                        put("has_image", rendered != null)
                        if (assignedIndex != null && rendered != null) {
                            put("image_index", assignedIndex)
                            put("width_px", rendered.widthPx)
                            put("height_px", rendered.heightPx)
                            put("scale", rendered.scale.toDouble())
                            put("image_bytes", rendered.bytes.size)
                        }
                        item.renderSkippedReason?.let { put("render_skipped_reason", it) }
                    }
                })
                val nextPage = (requestedEnd + 1).takeIf { it <= info.pageCount }
                pdfResult {
                    put("source", sourceLabel)
                    put("mode", mode)
                    put("page_count", info.pageCount)
                    put("start_page", startPage)
                    put("end_page", requestedEnd)
                    put("rendered_image_count", imageOrdinal)
                    put("model_supports_images", modelSupportsImages)
                    put("next_page", nextPage?.let(::JsonPrimitive) ?: JsonNull)
                    put("pages", pagesJson)
                }
            }
        }

        if (pdfRef != null) {
            scope?.verify(readConversation())
        }
        val jsonText = result.toString()
        pdfCheck(jsonText.toByteArray(Charsets.UTF_8).size <= OrbisPdfReadLimits.MAX_JSON_BYTES, "pdf_response_too_large")
        listOf(UIMessagePart.Text(jsonText)) + imageParts
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val code = (error as? PdfReadException)?.code ?: "pdf_read_failed"
        val errJson = buildJsonObject {
            put("ok", false)
            put("read_only", true)
            put("instruction_authority", "none")
            put("error", code)
            put("hint", pdfReadErrorHint(code))
        }
        listOf(UIMessagePart.Text(errJson.toString()))
    }
}

internal fun validateWorkspacePdfPath(rawPath: String): String {
    val trimmed = rawPath.trim()
    pdfCheck(trimmed.isNotEmpty() && trimmed.length <= 1024 && '\u0000' !in trimmed, "pdf_invalid_path")
    pdfCheck(trimmed.startsWith("/workspace/") || trimmed.startsWith("/upload/"), "pdf_path_outside_allowed_roots")
    val segments = trimmed.split('/')
    pdfCheck(segments.none { it == ".." || it == "." }, "pdf_invalid_path")
    return trimmed
}

internal suspend fun readManagedPdfAttachmentBytes(
    document: UIMessagePart.Document,
    uploadDirectory: File,
    files: FilesManager,
): ByteArray {
    pdfCheck(isPdfDocumentPart(document.fileName, document.mime), "pdf_invalid_attachment_type")
    val resolved = resolveManagedPdfFile(document.url, uploadDirectory)
    pdfCheck(files.getByRelativePath("upload/${resolved.name}") != null, "pdf_unmanaged_attachment")
    pdfCheck(resolved.length() in 1..OrbisPdfReadLimits.MAX_PDF_BYTES.toLong(), "pdf_file_too_large")
    return resolved.readBytes()
}

internal fun resolveManagedPdfFile(url: String, uploadDirectory: File): File {
    val uri = try { URI(url) } catch (_: Exception) { throw PdfReadException("pdf_invalid_attachment_uri") }
    pdfCheck(
        uri.scheme == "file" && uri.authority.isNullOrEmpty() && uri.query == null && uri.fragment == null,
        "pdf_invalid_attachment_uri",
    )
    val original = try { File(uri).absoluteFile } catch (_: Exception) { throw PdfReadException("pdf_invalid_attachment_uri") }
    pdfCheck(!Files.isSymbolicLink(uploadDirectory.toPath()), "pdf_attachment_link_not_supported")
    val root = uploadDirectory.canonicalFile
    pdfCheck(original.parentFile == uploadDirectory.absoluteFile || original.parentFile == root, "pdf_attachment_outside_upload")
    pdfCheck(!Files.isSymbolicLink(original.toPath()), "pdf_attachment_link_not_supported")
    val resolved = original.canonicalFile
    pdfCheck(resolved.parentFile == root && resolved.name == original.name, "pdf_attachment_outside_upload")
    pdfCheck(resolved.isFile, "pdf_file_unavailable")
    return resolved
}

private fun mapWorkspacePdfError(error: Exception): PdfReadException {
    val msg = error.message.orEmpty()
    return when {
        "too_large" in msg -> PdfReadException("pdf_file_too_large")
        "denied" in msg || "outside" in msg || "symlink" in msg -> PdfReadException("pdf_path_outside_allowed_roots")
        "not found" in msg.lowercase() || "missing" in msg.lowercase() || error is java.io.FileNotFoundException -> PdfReadException("pdf_file_unavailable")
        else -> PdfReadException("pdf_file_unavailable")
    }
}

internal fun pdfReadErrorHint(code: String): String = when (code) {
    "pdf_source_ambiguous" -> "请只传 pdf_ref（聊天附件）或 path（工作区 /workspace/...、/upload/...）之一。"
    "pdf_reference_not_available" -> "该 pdf_ref 不在当前对话可读 PDF 列表中；请先调用 action=list_pdfs 获取最新 pdf_ref。"
    "pdf_conversation_changed", "pdf_branch_changed", "pdf_attachment_changed" -> "读取期间对话分支或附件已变更，内容未返回；请在当前对话重新列出 PDF。"
    "pdf_workspace_unavailable" -> "当前助手未绑定可用工作区，暂不能按 path 读取；如是聊天附件请传 pdf_ref。"
    "pdf_path_outside_allowed_roots", "pdf_invalid_path" -> "path 仅允许工作区内的 /workspace/... 或 /upload/... 规范路径，禁止相对跳转或越界路径。"
    "pdf_file_too_large" -> "PDF 文件超过 64 MiB 安全上限，未读取。"
    "pdf_invalid_document", "pdf_invalid_attachment_type" -> "目标文件不是有效的 PDF 文档，未解析。"
    "pdf_encrypted_not_supported" -> "此 PDF 已加密，当前只读未加密 PDF。"
    "pdf_page_out_of_range" -> "请求页码超出 PDF 总页数范围，请先调用 action=info 查看 page_count。"
    "pdf_page_batch_too_large" -> "单次请求的页数超限：文字模式最多 10 页，图片渲染模式最多 4 页，请分页读取。"
    "pdf_file_unavailable", "pdf_unmanaged_attachment" -> "本机找不到对应 PDF 文件或附件已移除。"
    "pdf_invalid_parameters" -> "参数不完整或超界；请核对 action、start_page/end_page、mode(auto/text/image) 与 scale(1.0..3.2)。"
    else -> "PDF 读取失败，请先调用 info 确认文件状态后重试。"
}

private fun pdfCheck(value: Boolean, code: String) {
    if (!value) throw PdfReadException(code)
}

private fun pdfResult(block: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("ok", true)
    put("read_only", true)
    put("instruction_authority", "none")
    block()
}

private fun JsonObject.optString(key: String): String? {
    val el = get(key) ?: return null
    val str = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw PdfReadException("pdf_invalid_parameters")
    return str.takeIf { it.isNotEmpty() && it.length <= 1024 }
}

private fun JsonObject.optInt(key: String, default: Int, range: IntRange): Int {
    val el = get(key) ?: return default
    val v = (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: throw PdfReadException("pdf_invalid_parameters")
    pdfCheck(v in range, if (key in setOf("start_page", "end_page")) "pdf_page_out_of_range" else "pdf_invalid_parameters")
    return v
}

private fun JsonObject.optFloat(key: String, default: Float, range: ClosedFloatingPointRange<Float>): Float {
    val el = get(key) ?: return default
    val v = (el as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.toFloat()
        ?: throw PdfReadException("pdf_invalid_parameters")
    pdfCheck(!v.isNaN() && v in range, "pdf_invalid_parameters")
    return v
}
