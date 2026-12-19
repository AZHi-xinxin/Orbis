package me.rerere.rikkahub.data.orbis.spaces

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SecretBaseTransferTest {
    @get:Rule val temp = TemporaryFolder()

    private fun openTestStore(tag: String): OrbisCompanionSpacesStore {
        val base = temp.newFolder("spaces-$tag")
        val root = File(File(base, "orbis-companion-spaces").apply { mkdirs() }, UUID.randomUUID().toString())
        return OrbisCompanionSpacesStore(root)
    }

    @Test
    fun singleStoryDefaultTxtAndOptionalFormatsExportAndRoundTripCleanly() {
        val store = openTestStore("single")
        val created = store.saveHumanStory("初雪番外", "写一段下初雪的深夜重逢", "midnight")
        val story = store.writeStoryBody(created.id, "雪落在屋檐上，灯还亮着。\n<script>alert(1)</script>", created.revision)
        val zone = ZoneId.of("Asia/Shanghai")

        // Default TXT format round-trips title, paper, prompt, and body
        val txtBytes = exportSecretBaseSingleStoryBytes(story, "伙伴", SecretBaseExportFormat.TXT, zone = zone)
        val txtText = txtBytes.toString(Charsets.UTF_8)
        assertTrue(txtText.contains("《初雪番外》"))
        assertTrue(txtText.contains("[信纸] 夜航"))
        assertTrue(txtText.contains("【原番外指令】"))
        assertTrue(txtText.contains("【番外正文】"))

        val parsedTxt = parseSecretBaseImportFile("初雪番外.txt", txtBytes).single()
        assertEquals("初雪番外", parsedTxt.title)
        assertEquals("midnight", parsedTxt.paper)
        assertEquals("写一段下初雪的深夜重逢", parsedTxt.prompt)
        assertEquals("雪落在屋檐上，灯还亮着。\n<script>alert(1)</script>", parsedTxt.body)

        // Markdown format also round-trips cleanly
        val mdBytes = exportSecretBaseSingleStoryBytes(story, "伙伴", SecretBaseExportFormat.MARKDOWN, zone = zone)
        val parsedMd = parseSecretBaseImportFile("初雪番外.md", mdBytes).single()
        assertEquals("初雪番外", parsedMd.title)
        assertEquals("midnight", parsedMd.paper)
        assertEquals("写一段下初雪的深夜重逢", parsedMd.prompt)

        // HTML format escapes user/AI text and applies paper palette
        val htmlText = exportSecretBaseSingleStoryBytes(story, "伙伴", SecretBaseExportFormat.HTML, zone = zone).toString(Charsets.UTF_8)
        assertTrue(htmlText.contains("#252A43"))
        assertTrue(htmlText.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(htmlText.contains("<script>alert(1)</script>"))

        // JSON format preserves everything losslessly
        val jsonBytes = exportSecretBaseSingleStoryBytes(story.copy(pinned = true), "伙伴", SecretBaseExportFormat.JSON, zone = zone)
        val parsedJson = parseSecretBaseImportFile("初雪番外.json", jsonBytes).single()
        assertEquals("初雪番外", parsedJson.title)
        assertTrue(parsedJson.pinned)
        assertEquals("midnight", parsedJson.paper)
        assertEquals(story.body, parsedJson.body)
    }

    @Test
    fun batchExportFormatsRoundTripAndImportNeverOverwritesExistingStories() {
        val src = openTestStore("batch-src")
        val s1 = src.saveHumanStory("成长史·上", "从我的童年写起", "kraft").let {
            src.writeStoryBody(it.id, "这是第一段成长史正文。", it.revision)
        }
        val s2 = src.saveHumanStory("成长史·下", "写到相遇并汇成一线", "floral").let {
            src.writeStoryBody(it.id, "这是第二段相遇正文。", it.revision)
        }
        src.setStoryPinned(s2.id, true)
        val stories = src.snapshot().stories

        // Default batch TXT collection splits cleanly back into 2 stories in pinned order
        val txtBatch = exportSecretBaseBatchBytes(stories, "测试伙伴", SecretBaseBatchExportFormat.TXT)
        val parsedFromTxt = parseSecretBaseImportFile("全部番外.txt", txtBatch)
        assertEquals(2, parsedFromTxt.size)
        assertEquals("成长史·下", parsedFromTxt[0].title)
        assertEquals("floral", parsedFromTxt[0].paper)
        assertEquals("写到相遇并汇成一线", parsedFromTxt[0].prompt)
        assertEquals("这是第二段相遇正文。", parsedFromTxt[0].body)
        assertEquals("成长史·上", parsedFromTxt[1].title)
        assertEquals("kraft", parsedFromTxt[1].paper)

        // Batch Markdown collection splits cleanly
        val mdBatch = exportSecretBaseBatchBytes(stories, "测试伙伴", SecretBaseBatchExportFormat.MARKDOWN)
        assertEquals(2, parseSecretBaseImportFile("全部番外.md", mdBatch).size)

        // Batch HTML includes TOC links
        val htmlBatch = exportSecretBaseBatchBytes(stories, "测试伙伴", SecretBaseBatchExportFormat.HTML).toString(Charsets.UTF_8)
        assertTrue(htmlBatch.contains("href=\"#story-1\""))
        assertTrue(htmlBatch.contains("href=\"#story-2\""))

        // Batch ZIP imports losslessly into a destination store without touching existing stories
        val zipBatch = exportSecretBaseBatchBytes(stories, "测试伙伴", SecretBaseBatchExportFormat.ZIP)
        val dst = openTestStore("batch-dst")
        val existing = dst.saveHumanStory("原有番外", "不要动我", "letter")
        val candidates = parseSecretBaseImportFile("全部番外.zip", zipBatch)
        val added = dst.importStories(candidates)
        assertEquals(2, added.size)
        val finalSnap = dst.snapshot()
        assertEquals(3, finalSnap.stories.size)
        assertTrue(finalSnap.stories.any { it.id == existing.id && it.title == "原有番外" })
        assertTrue(finalSnap.stories.any { it.title == "成长史·下" && it.pinned && it.paper == "floral" })

        // Plain external TXT without markers imports smoothly with default prompt
        val plain = parseSecretBaseImportFile("海边重逢.txt", "夕阳落在海面上，风很轻。".toByteArray(Charsets.UTF_8)).single()
        assertEquals("海边重逢", plain.title)
        assertEquals(SECRET_BASE_IMPORT_DEFAULT_PROMPT, plain.prompt)
        assertEquals("夕阳落在海面上，风很轻。", plain.body)

        // Third-party ZIP with zip-slip entry skips traversal safely
        val dirtyZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("../escape.txt"))
                zip.write("evil".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("__MACOSX/._ignore.txt"))
                zip.write("mac".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("番外一.txt"))
                zip.write("一段干净的番外正文。".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val safeParsed = parseSecretBaseImportFile("外部番外.zip", dirtyZip)
        assertEquals(1, safeParsed.size)
        assertEquals("番外一", safeParsed.single().title)
    }
}
