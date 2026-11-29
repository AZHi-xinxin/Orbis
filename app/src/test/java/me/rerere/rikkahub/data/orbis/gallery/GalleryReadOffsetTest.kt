package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GalleryReadOffsetTest {
    @get:Rule val temp = TemporaryFolder()
    private fun repo() = GalleryRepository(File(temp.root, "orbis-gallery/owner"))
    private fun read(id: String, offset: Int, revision: Int = 1): JsonObject = runBlocking {
        val tool = createGalleryTools({ repo() }, false).single { it.name == "orbis_gallery_read" }
        Json.parseToJsonElement((tool.execute(buildJsonObject { put("id", id); put("revision", revision); put("offset", offset) }).single() as UIMessagePart.Text).text).jsonObject
    }
    @Test fun observedOffsetsInsideChineseCharactersReturnSafePositionsAndThenReadSuccessfully() {
        val source = "a" + "汉".repeat(10000)
        val item = repo().save("长文", "text", source); val before = repo().snapshot()
        for (offset in listOf(20000, 24000)) {
            val failure = read(item.id, offset)
            assertFalse(failure.getValue("ok").jsonPrimitive.boolean)
            assertEquals("gallery_read_offset_invalid", failure.getValue("code").jsonPrimitive.content)
            assertEquals("inside_utf8_character", failure.getValue("reason").jsonPrimitive.content)
            assertEquals(30001, failure.getValue("total_bytes").jsonPrimitive.int)
            val corrected = failure.getValue("suggested_offset").jsonPrimitive.int
            assertTrue(corrected < offset && offset - corrected <= 2)
            val result = read(item.id, corrected)
            assertTrue(result.getValue("ok").jsonPrimitive.boolean)
            assertEquals("utf8_bytes", result.getValue("offset_unit").jsonPrimitive.content)
            assertEquals(source.toByteArray().copyOfRange(corrected, source.toByteArray().size).toString(Charsets.UTF_8), result.getValue("utf8_fragment").jsonPrimitive.content)
        }
        assertEquals(before, repo().snapshot()); assertEquals(source, repo().body(item.id))
    }
    @Test fun outOfRangeIsDistinctFromCharacterBoundaryAndShowsNoPrivateText() {
        val item = repo().save("短文", "text", "PRIVATE短文")
        val failure = read(item.id, 24000)
        assertEquals("out_of_range", failure.getValue("reason").jsonPrimitive.content)
        assertEquals(item.current.bytes, failure.getValue("total_bytes").jsonPrimitive.int)
        assertEquals(0, failure.getValue("suggested_offset").jsonPrimitive.int)
        assertFalse(failure.toString().contains("PRIVATE")); assertFalse(failure.toString().contains(temp.root.path))
        assertTrue(read(item.id, 0).getValue("ok").jsonPrimitive.boolean)
    }
    @Test fun largeValidOffsetsWorkAndExactEndIsNotAnError() {
        val item = repo().save("ASCII", "text", "a".repeat(30000))
        for (offset in listOf(20000, 24000, 30000)) {
            val result = read(item.id, offset)
            assertTrue(result.getValue("ok").jsonPrimitive.boolean)
            assertEquals(30000 - offset, result.getValue("utf8_fragment").jsonPrimitive.content.length)
            assertEquals(JsonNull, result["next_offset"])
        }
    }
    @Test fun returnedOffsetsReconstructUnicodeHtmlExactlyAndCanLocateAPatch() {
        val source = "🌙汉字<br>\r\n".repeat(4000) + "只改这句<br>保留标签"
        val item = repo().save("HTML", "html", source)
        var offset = 0; val output = StringBuilder()
        while (true) {
            val page = read(item.id, offset); assertTrue(page.getValue("ok").jsonPrimitive.boolean)
            output.append(page.getValue("utf8_fragment").jsonPrimitive.content)
            if (page["next_offset"] == JsonNull) break
            val next = page.getValue("next_offset").jsonPrimitive.int; assertTrue(next > offset); offset = next
        }
        assertEquals(source, output.toString())
        repo().patch(item.id, 1, "只改这句<br>", "只改一个字<br>", "ai")
        assertEquals(source.replace("只改这句<br>", "只改一个字<br>"), repo().body(item.id))
        assertEquals(source, repo().body(item.id, 1))
    }
    @Test fun emojiBoundarySuggestsTheWholeCodePointAndAppendOffsetKeepsItsOwnMeaning() {
        val failure = assertThrows(GalleryReadOffsetProblem::class.java) { gallerySlice("x🌙z".toByteArray(), 4) }
        assertEquals(1, failure.suggestedOffset)
        assertEquals("🌙z", gallerySlice("x🌙z".toByteArray(), failure.suggestedOffset).first)
        assertTrue(galleryErrorText(failure).contains("UTF-8"))
        assertTrue(galleryErrorText(IllegalArgumentException("gallery_offset_invalid")).contains("草稿追加"))
    }
}
