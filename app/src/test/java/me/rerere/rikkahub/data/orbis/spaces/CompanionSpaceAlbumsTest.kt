package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisCompanionSpaceTools
import me.rerere.rikkahub.data.ai.tools.executeCompanionSpaceTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSpaceAlbumsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val jpegSample = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

    private fun store() = OrbisCompanionSpacesStore(
        File(temp.root, "orbis-companion-spaces/1c66025d-e84f-4c0e-9f08-b2ca044be81a")
    )

    @Test
    fun albumCrudMoveAndSafeDeletePreservesPhotos() {
        val repo = store()
        val media = repo.addMedia(jpegSample, "image/jpeg")
        val p1 = repo.addPhoto(media.id, "日常照")
        val album = repo.createAlbum("头像图库", "专门放双人头像与抽象图", tone = "sage", wallStyle = "collage", pinned = true)
        val p2 = repo.addPhoto(media.id, "双人情头", albumId = album.id)

        assertNull(p1.albumId)
        assertEquals(album.id, p2.albumId)

        // Move p1 into album
        val moved = repo.setPhotoAlbum(p1.id, album.id)
        assertEquals(album.id, moved.albumId)
        assertEquals(2, repo.snapshot().photos.count { it.albumId == album.id })

        // Update album cover & name
        val updated = repo.updateAlbum(album.id, name = "精选头像库", coverMediaId = media.id)
        assertEquals("精选头像库", updated.name)
        assertEquals(media.id, updated.coverMediaId)

        // Safe delete preserves both photos in default album (albumId == null)
        repo.deleteAlbum(album.id, deletePhotos = false)
        val after = repo.snapshot()
        assertTrue(after.albums.isEmpty())
        assertEquals(2, after.photos.size)
        assertTrue(after.photos.all { it.albumId == null })
    }

    @Test
    fun photoWallToolSupportsAlbumFilteringAndStickerImportDedup() = runBlocking {
        val repo = store()
        val tools = createOrbisCompanionSpaceTools(
            loadStickerImage = { id -> if (id == "stk_01") jpegSample else null },
        ) { repo }
        val photoTool = tools.first { it.name == "orbis_photo_wall" }

        // Create album via tool
        val createRes = Json.parseToJsonElement(
            (photoTool.execute(buildJsonObject {
                put("action", "album_create")
                put("name", "抽象图库")
                put("tone", "rose")
                put("wall_style", "collage")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(createRes["ok"]!!.jsonPrimitive.boolean)
        val albumId = createRes["album_id"]!!.jsonPrimitive.content

        // Save sticker into album (twice -> second deduplicates)
        val save1 = Json.parseToJsonElement(
            (photoTool.execute(buildJsonObject {
                put("action", "save_sticker")
                put("sticker_id", "stk_01")
                put("album_id", albumId)
                put("text", "搞笑猫猫")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(save1["ok"]!!.jsonPrimitive.boolean)
        assertFalse(save1["already_saved"]!!.jsonPrimitive.boolean)
        assertEquals(albumId, save1["album_id"]!!.jsonPrimitive.content)

        val save2 = Json.parseToJsonElement(
            (photoTool.execute(buildJsonObject {
                put("action", "save_sticker")
                put("sticker_id", "stk_01")
                put("album_id", albumId)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(save2["already_saved"]!!.jsonPrimitive.boolean)

        // Filter list by album_id vs default
        val albumList = Json.parseToJsonElement(
            (executeCompanionSpaceTool(repo, "photo_wall", buildJsonObject {
                put("action", "list")
                put("album_id", albumId)
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(1, albumList["total"]!!.jsonPrimitive.int)

        val defaultList = Json.parseToJsonElement(
            (executeCompanionSpaceTool(repo, "photo_wall", buildJsonObject {
                put("action", "list")
                put("album_id", "default")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(0, defaultList["total"]!!.jsonPrimitive.int)

        // album_list summarizes counts
        val albumsSummary = Json.parseToJsonElement(
            (executeCompanionSpaceTool(repo, "photo_wall", buildJsonObject {
                put("action", "album_list")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(1, albumsSummary["albums"]!!.jsonArray.size)
        assertEquals(1, albumsSummary["albums"]!!.jsonArray.first().jsonObject["photo_count"]!!.jsonPrimitive.int)
    }
}
