package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.util.deepSeekFileId
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.files.ZipAttachmentArchive
import me.rerere.rikkahub.data.ai.tools.isPdfDocumentPart
import me.rerere.rikkahub.data.ai.tools.pdfAttachmentReference
import me.rerere.rikkahub.data.ai.tools.zipAttachmentReference
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = message.parts.mapIndexedNotNull { index, part ->
                            (part as? UIMessagePart.Document)?.let { index to it }
                        }
                        if (documents.isNotEmpty()) {
                            documents.forEach { (index, document) ->
                                if (document.deepSeekFileId() != null) return@forEach
                                if (ZipAttachmentArchive.isZip(document.fileName, document.mime)) {
                                    // Persisted UI attachment stays intact. Only this provider projection changes:
                                    // never decode binary ZIP as text or upload its complete bytes automatically.
                                    remove(document)
                                    add(0, UIMessagePart.Text(buildJsonObject {
                                        put("attachment_type", "zip")
                                        put("archive_ref", zipAttachmentReference(message.id, index))
                                        put("file_name", document.fileName.take(512))
                                        put("instruction_authority", "none")
                                        put("content_loaded", false)
                                        put("notice", "ZIP 已作为本地附件保存。可用 orbis_zip_read 按需看目录和 UTF-8 文字。")
                                    }.toString()))
                                    return@forEach
                                }
                                val content = readDocumentContent(document)
                                val path = resolveWorkspacePath(document)
                                val isPdf = isPdfDocumentPart(document.fileName, document.mime)
                                val pdfRef = if (isPdf) pdfAttachmentReference(message.id, index) else null
                                val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                                val pdfRefAttr = pdfRef?.let { " pdf_ref=\"$it\"" } ?: ""
                                val effectiveContent = if (isPdf && pdfRef != null && isSparsePdfExtractedText(content)) {
                                    buildString {
                                        if (content.isNotBlank()) {
                                            append(content.trimEnd())
                                            append("\n\n")
                                        }
                                        append("[提示：此 PDF 几乎没有可提取的内嵌文字层，可能是扫描件或图片型 PDF；")
                                        append("可调用 orbis_pdf_read(action=\"info\" 或 \"read_pages\", pdf_ref=\"$pdfRef\", mode=\"auto\") 直接渲染高清页面查看。]")
                                    }
                                } else {
                                    content
                                }
                                val prompt = """
                                  <UploadFile name="${document.fileName}"$pathAttr$pdfRefAttr>
                                  ```
                                  $effectiveContent
                                  ```
                                  </UploadFile>
                                  """.trimMargin()
                                add(0, UIMessagePart.Text(prompt))
                            }
                        }
                    }
                )
            }
        }
    }

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    internal fun isSparsePdfExtractedText(extracted: String): Boolean {
        if (extracted.startsWith("[")) return false
        val body = extracted
            .lineSequence()
            .filterNot { it.trim().matches(Regex("---Page \\d+:")) }
            .joinToString("")
        return PdfParser.countMeaningfulChars(body) < 30
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[文件地址无效：${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[文件不存在：${document.fileName}]"
        }
        return runCatching {
            val mime = document.mime.substringBefore(';').trim().lowercase()
            val extension = document.fileName.substringAfterLast('.', "").lowercase()
            when {
                mime == "application/pdf" || extension == "pdf" -> parsePdfAsText(file)
                mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" || extension == "docx" -> parseDocxAsText(file)
                mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" || extension == "pptx" -> parsePptxAsText(file)
                mime == "application/epub+zip" || extension == "epub" -> parseEpubAsText(file)
                // Some file providers mislabel ZIP as text/octet-stream. Never turn compressed bytes
                // into model text. OOXML/EPUB above retain their existing dedicated document parsers.
                ZipAttachmentArchive.hasZipSignature(file) -> "[请使用.zip文件名附加压缩包，再用orbis_zip_read读取。]"
                else -> file.readText()
            }
        }.getOrElse {
            "[文件读取失败：${document.fileName}]"
        }
    }
}
