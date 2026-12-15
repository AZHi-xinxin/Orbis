package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.PdfDocumentInfo
import me.rerere.document.PdfPageContent
import me.rerere.document.PdfPageSummary
import me.rerere.document.PdfRenderedPage
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisPdfReadToolTest {

    private val fakePdfBytes = "%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF".toByteArray()
    private val fakeJpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    private class FakePdfEngine(
        private val info: PdfDocumentInfo,
        private val pageTexts: Map<Int, String> = emptyMap(),
    ) : OrbisPdfEngine {
        var lastRequestedScale: Float = -1f
        var lastMode: String = ""
        override fun inspect(bytes: ByteArray): PdfDocumentInfo = info

        override fun readPages(
            bytes: ByteArray,
            startPage: Int,
            endPage: Int,
            mode: String,
            renderScale: Float,
            allowImages: Boolean,
        ): List<PdfPageContent> {
            lastMode = mode
            lastRequestedScale = renderScale
            var rendered = 0
            return (startPage..endPage).map { p ->
                val text = pageTexts[p].orEmpty()
                val wantsImage = when (mode) {
                    "image" -> true
                    "text" -> false
                    else -> text.count { !it.isWhitespace() } < 40
                }
                val img = if (wantsImage && allowImages && rendered < OrbisPdfReadLimits.MAX_IMAGE_PAGES_PER_CALL) {
                    rendered++
                    PdfRenderedPage(p, 1200, 1600, renderScale, "image/jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
                } else null
                val skip = when {
                    !wantsImage -> null
                    !allowImages -> "model_no_vision"
                    img == null -> "render_page_limit_reached"
                    else -> null
                }
                PdfPageContent(p, 595f, 842f, text, false, img, skip)
            }
        }
    }

    private fun sampleConversation(
        assistantId: Uuid,
        conversationId: Uuid,
        messageId: Uuid,
        fileName: String = "lab-report.pdf",
    ): Conversation {
        val msg = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("帮我看下化验单"),
                UIMessagePart.Document(url = "file:///tmp/upload/lab.pdf", fileName = fileName, mime = "application/pdf"),
            ),
        )
        return Conversation(
            id = conversationId,
            assistantId = assistantId,
            messageNodes = listOf(MessageNode(messages = listOf(msg), selectIndex = 0)),
        )
    }

    @Test
    fun listInfoAndAutoTwoStageRenderForScannedPdf() = runBlocking {
        val assistantId = Uuid.random()
        val convId = Uuid.random()
        val msgId = Uuid.random()
        val conv = sampleConversation(assistantId, convId, msgId)
        val engine = FakePdfEngine(
            info = PdfDocumentInfo(
                pageCount = 2,
                encrypted = false,
                title = "血常规报告",
                author = "",
                subject = "",
                pages = listOf(
                    PdfPageSummary(1, 595f, 842f, 120, true),
                    PdfPageSummary(2, 595f, 842f, 4, false),
                ),
                scannedPageCount = 1,
            ),
            pageTexts = mapOf(
                1 to "这是一份完整的电子版第一页正文内容，包含足够多的可读字符不需要再渲染图片。".repeat(2),
                2 to "页2",
            ),
        )
        val tool = createOrbisPdfReadTool(
            assistantId = assistantId,
            conversationId = convId,
            sourceMessageIds = setOf(msgId),
            modelSupportsImages = true,
            hasWorkspace = false,
            readConversation = { conv },
            readChatPdfBytes = { fakePdfBytes },
            readWorkspacePdfBytes = null,
            engine = engine,
        )!!

        // 1. list_pdfs
        val listOut = tool.execute(buildJsonObject { put("action", "list_pdfs") })
        val listJson = Json.parseToJsonElement((listOut.first() as UIMessagePart.Text).text).jsonObject
        assertTrue(listJson["ok"]!!.jsonPrimitive.boolean)
        val ref = listJson["pdfs"]!!.jsonArray.first().jsonObject["pdf_ref"]!!.jsonPrimitive.content
        assertEquals(pdfAttachmentReference(msgId, 1), ref)

        // 2. info
        val infoOut = tool.execute(buildJsonObject {
            put("action", "info")
            put("pdf_ref", ref)
        })
        val infoJson = Json.parseToJsonElement((infoOut.first() as UIMessagePart.Text).text).jsonObject
        assertEquals(2, infoJson["page_count"]!!.jsonPrimitive.int)
        assertEquals(1, infoJson["scanned_page_count"]!!.jsonPrimitive.int)

        // 3. read_pages mode=auto -> page 1 text only, page 2 auto-rendered as JPEG image
        val readOut = tool.execute(buildJsonObject {
            put("action", "read_pages")
            put("pdf_ref", ref)
            put("start_page", 1)
            put("end_page", 2)
            put("scale", 2.8)
        })
        val readJson = Json.parseToJsonElement((readOut.first() as UIMessagePart.Text).text).jsonObject
        assertTrue(readJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, readJson["rendered_image_count"]!!.jsonPrimitive.int)
        assertEquals(2, readOut.size) // JSON text + 1 rendered page image
        assertTrue(readOut[1] is UIMessagePart.Image)
        assertEquals(2.8f, engine.lastRequestedScale, 0.01f)
        val pages = readJson["pages"]!!.jsonArray
        assertFalse(pages[0].jsonObject["has_image"]!!.jsonPrimitive.boolean)
        assertTrue(pages[1].jsonObject["has_image"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun nonVisionModelReportsHonestSkipReason() = runBlocking {
        val assistantId = Uuid.random()
        val engine = FakePdfEngine(
            info = PdfDocumentInfo(1, false, "", "", "", listOf(PdfPageSummary(1, 595f, 842f, 0, false)), 1),
            pageTexts = mapOf(1 to ""),
        )
        val tool = createOrbisPdfReadTool(
            assistantId = assistantId,
            conversationId = null,
            sourceMessageIds = null,
            modelSupportsImages = false,
            hasWorkspace = true,
            readConversation = { null },
            readChatPdfBytes = { error("unused") },
            readWorkspacePdfBytes = { fakePdfBytes },
            engine = engine,
        )!!

        val out = tool.execute(buildJsonObject {
            put("action", "read_pages")
            put("path", "/workspace/scans/report.pdf")
            put("start_page", 1)
            put("end_page", 1)
        })
        val json = Json.parseToJsonElement((out.first() as UIMessagePart.Text).text).jsonObject
        assertTrue(json["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, json["rendered_image_count"]!!.jsonPrimitive.int)
        assertEquals(1, out.size)
        assertEquals(
            "model_no_vision",
            json["pages"]!!.jsonArray.first().jsonObject["render_skipped_reason"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun rejectsTraversalAmbiguousSourceEncryptedAndBatchOverLimit() = runBlocking {
        val assistantId = Uuid.random()
        val engine = FakePdfEngine(
            info = PdfDocumentInfo(10, false, "", "", "", emptyList(), 10),
        )
        val tool = createOrbisPdfReadTool(
            assistantId = assistantId,
            conversationId = null,
            sourceMessageIds = null,
            modelSupportsImages = true,
            hasWorkspace = true,
            readConversation = { null },
            readChatPdfBytes = { error("unused") },
            readWorkspacePdfBytes = { fakePdfBytes },
            engine = engine,
        )!!

        fun callError(args: JsonObject): String {
            val out = runBlocking { tool.execute(args) }
            val obj = Json.parseToJsonElement((out.first() as UIMessagePart.Text).text).jsonObject
            assertFalse(obj["ok"]!!.jsonPrimitive.boolean)
            return obj["error"]!!.jsonPrimitive.content
        }

        assertEquals(
            "pdf_path_outside_allowed_roots",
            callError(buildJsonObject { put("action", "info"); put("path", "/etc/passwd") }),
        )
        assertEquals(
            "pdf_invalid_path",
            callError(buildJsonObject { put("action", "info"); put("path", "/workspace/../secret.pdf") }),
        )
        assertEquals(
            "pdf_source_ambiguous",
            callError(buildJsonObject {
                put("action", "info")
                put("pdf_ref", "pdf:abc:0")
                put("path", "/workspace/a.pdf")
            }),
        )
        assertEquals(
            "pdf_page_batch_too_large",
            callError(buildJsonObject {
                put("action", "read_pages")
                put("path", "/workspace/a.pdf")
                put("mode", "image")
                put("start_page", 1)
                put("end_page", 5)
            }),
        )
        assertEquals(
            "pdf_invalid_parameters",
            callError(buildJsonObject {
                put("action", "read_pages")
                put("path", "/workspace/a.pdf")
                put("scale", 5.0)
            }),
        )
    }

    @Test
    fun sparseExtractedTextDetectorIdentifiesScannedPdf() {
        assertTrue(DocumentAsPromptTransformer.isSparsePdfExtractedText("---Page 1:\n\n---Page 2:\n  \n"))
        assertFalse(DocumentAsPromptTransformer.isSparsePdfExtractedText("---Page 1:\n这是一份完整的文本型 PDF 文档，包含正文与标题等大量可读汉字内容。\n"))
        assertFalse(DocumentAsPromptTransformer.isSparsePdfExtractedText("[此 PDF 已加密，需要密码才能读取]"))
    }
}
