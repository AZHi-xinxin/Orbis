package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class GalleryTransferTest {
    @get:Rule val temp = TemporaryFolder()

    private fun openTestRepo(name: String): GalleryRepository {
        val parent = temp.newFolder("orbis-gallery-$name")
        val galleryDir = java.io.File(parent, "orbis-gallery").apply { mkdirs() }
        return GalleryRepository(java.io.File(galleryDir, "assistant-$name"))
    }

    @Test
    fun singleItemExportSupportsDefaultHtmlAndOptionalFormatsWithEscapingAndJsonRoundTrip() {
        val repo = openTestRepo("single")
        val htmlBody = "<!doctype html><html><body><h1>星夜礼物</h1><script>console.log(1)</script><p>给你的纪念页</p></body></html>"
        val htmlItem = repo.save("星夜纪念页", "html", htmlBody)
        val textItem = repo.save("手写小纸条", "text", "第一行 <script>alert(1)</script>\n第二行")
        repo.favorite(textItem.id, true)
        val formJson = galleryJson.encodeToString(
            GalleryQuestionnaire(
                respondent = "human",
                description = "周末问卷",
                questions = listOf(
                    GalleryQuestion("q1", "最喜欢喝什么？", "single", listOf("红茶", "拿铁"), required = true),
                    GalleryQuestion("q2", "一句话心情", "text"),
                ),
            )
        )
        val formItem = repo.save("周末小问卷", "questionnaire", formJson)
        val answerRef = repo.submit(formItem.id, formItem.current.revision, "human", mapOf("q1" to listOf("红茶"), "q2" to listOf("天气很好")))
        val loadedAnswers = listOf(repo.answers(answerRef.id))
        val zone = ZoneId.of("Asia/Shanghai")

        // HTML default preserves HTML gifts byte-for-byte
        val exportedHtml = exportGalleryItemBytes(htmlItem, 1, htmlBody, emptyList(), GalleryExportFormat.HTML, zone).toString(Charsets.UTF_8)
        assertEquals(htmlBody, exportedHtml)

        // HTML export of text item escapes tags safely
        val textAsHtml = exportGalleryItemBytes(textItem, 1, repo.body(textItem.id), emptyList(), GalleryExportFormat.HTML, zone).toString(Charsets.UTF_8)
        assertTrue(textAsHtml.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(textAsHtml.contains("<script>alert(1)</script>"))

        // HTML export of questionnaire includes questions and answers
        val formAsHtml = exportGalleryItemBytes(formItem, 1, formJson, loadedAnswers, GalleryExportFormat.HTML, zone).toString(Charsets.UTF_8)
        assertTrue(formAsHtml.contains("周末小问卷"))
        assertTrue(formAsHtml.contains("最喜欢喝什么？"))
        assertTrue(formAsHtml.contains("红茶"))
        assertTrue(formAsHtml.contains("天气很好"))

        // TXT export of HTML strips <script>
        val htmlAsTxt = exportGalleryItemBytes(htmlItem, 1, htmlBody, emptyList(), GalleryExportFormat.TXT, zone).toString(Charsets.UTF_8)
        assertTrue(htmlAsTxt.contains("星夜礼物"))
        assertTrue(htmlAsTxt.contains("给你的纪念页"))
        assertFalse(htmlAsTxt.contains("console.log"))

        // Markdown export of questionnaire
        val formAsMd = exportGalleryItemBytes(formItem, 1, formJson, loadedAnswers, GalleryExportFormat.MARKDOWN, zone).toString(Charsets.UTF_8)
        assertTrue(formAsMd.contains("# 周末小问卷"))
        assertTrue(formAsMd.contains("答：红茶"))

        // JSON export round-trips losslessly into another shelf
        val jsonBytes = exportGalleryItemBytes(repo.snapshot().items.first { it.id == textItem.id }, 1, repo.body(textItem.id), emptyList(), GalleryExportFormat.JSON, zone)
        val parsed = parseGalleryImportFile("手写小纸条.json", jsonBytes)
        assertEquals(1, parsed.size)
        assertEquals("手写小纸条", parsed.single().title)
        assertEquals("text", parsed.single().kind)
        assertTrue(parsed.single().favorite)
        assertEquals(repo.body(textItem.id), parsed.single().content)
    }

    @Test
    fun batchZipExportAndImportPreservesAllKindsLosslesslyAndSkipsZipSlip() {
        val source = openTestRepo("batch-src")
        val htmlBody = "<!doctype html><html><body><p>礼盒内容</p></body></html>"
        val htmlItem = source.save("纪念礼盒", "html", htmlBody)
        source.setPinned(htmlItem.id, true)
        val textItem = source.save("备忘录", "text", "明天一起散步")
        source.favorite(textItem.id, true)
        val formJson = galleryJson.encodeToString(
            GalleryQuestionnaire(
                respondent = "ai",
                questions = listOf(GalleryQuestion("q1", "今天的关键词？", "text", required = true)),
            )
        )
        source.save("每日一问", "questionnaire", formJson)

        // Default HTML ZIP avoids redundant raw copy for native html items
        val htmlZipBytes = exportGalleryShelfZipBytes(source, "伙伴的格子", GalleryExportFormat.HTML)
        val htmlZipEntries = listZipEntryNames(htmlZipBytes)
        assertTrue(htmlZipEntries.any { it.endsWith(".html") && it.contains("纪念礼盒") })
        assertTrue(htmlZipEntries.contains(GALLERY_ZIP_MANIFEST_NAME))
        assertFalse("Native HTML item should not duplicate into .orbis-raw", htmlZipEntries.any { it.contains(htmlItem.id) && it.startsWith(".orbis-raw/") })

        // Even when exported as TXT for reading, re-importing restores ALL 3 items losslessly without overwriting existing items
        val txtZipBytes = exportGalleryShelfZipBytes(source, "伙伴的格子", GalleryExportFormat.TXT)
        val target = openTestRepo("batch-dst")
        target.save("原本就在的作品", "text", "不可被覆盖")

        val importedCandidates = parseGalleryImportFile("伙伴的格子-txt-全部导出.zip", txtZipBytes)
        assertEquals(3, importedCandidates.size)
        val result = importGalleryCandidates(target, importedCandidates)
        assertEquals(3, result.imported)
        assertEquals(0, result.skipped)

        val targetSnap = target.snapshot()
        assertEquals(4, targetSnap.items.size)
        val restoredHtml = targetSnap.items.first { it.title == "纪念礼盒" }
        assertEquals("html", restoredHtml.kind)
        assertTrue(restoredHtml.pinned)
        assertEquals(htmlBody, target.body(restoredHtml.id))

        val restoredText = targetSnap.items.first { it.title == "备忘录" }
        assertEquals("text", restoredText.kind)
        assertTrue(restoredText.favorite)
        assertEquals("明天一起散步", target.body(restoredText.id))

        val restoredForm = targetSnap.items.first { it.title == "每日一问" }
        assertEquals("questionnaire", restoredForm.kind)
        assertEquals(1, parseGalleryQuestionnaire(target.body(restoredForm.id)).questions.size)

        // Third-party plain ZIP with zip-slip entry skips unsafe path and imports valid files
        val customZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("../evil.txt"))
                zip.write("bad".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("__MACOSX/._ghost.html"))
                zip.write("mac".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("folder/小卡片.html"))
                zip.write("<html><body>你好</body></html>".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("随笔.md"))
                zip.write("# 随笔\n晴天".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val parsedPlain = parseGalleryImportFile("外部打包.zip", customZip)
        assertEquals(2, parsedPlain.size)
        assertEquals(setOf("小卡片", "随笔"), parsedPlain.map { it.title }.toSet())
        assertEquals("html", parsedPlain.first { it.title == "小卡片" }.kind)
        assertEquals("text", parsedPlain.first { it.title == "随笔" }.kind)
    }

    private fun listZipEntryNames(bytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                names += e.name
                zip.closeEntry()
            }
        }
        return names
    }
}
