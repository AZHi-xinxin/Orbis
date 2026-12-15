package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.gif.OrbisGifCodec
import me.rerere.rikkahub.data.orbis.market.MarketStickerLimits
import me.rerere.rikkahub.data.orbis.market.compressGifStickerForMarket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisStickerCompressToolTest {

    private fun makeOversizedGif(): ByteArray {
        val w = 360
        val h = 360
        val frames = (0 until 6).map { fi ->
            val px = IntArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                (0xFF shl 24) or (((x * 3 + fi * 40) and 0xFF) shl 16) or (((y * 2 + fi * 20) and 0xFF) shl 8) or ((x + y + fi * 15) and 0xFF)
            }
            OrbisGifCodec.ScaledFrame(100, px)
        }
        return OrbisGifCodec.encodeGif(w, h, frames, maxColors = 64)
    }

    @Test
    fun compressesLocalGifStickerAndSavesMarketReadyCopyLocally() = runTest {
        val sourceGif = makeOversizedGif()
        var savedBytes: ByteArray? = null
        var savedTags: List<String>? = null

        val tool = createOrbisStickerCompressTool(
            loadLocalSticker = { id ->
                if (id == "st000007") sourceGif to listOf("抱抱", "动图") else null
            },
            loadChatImage = { null },
            compress = { raw, maxEdge -> compressGifStickerForMarket(raw, maxEdge = maxEdge) },
            saveToLibrary = { bytes, tags ->
                savedBytes = bytes
                savedTags = tags
                OrbisSticker(
                    id = "st000008",
                    tags = tags,
                    format = "gif",
                    width = 240,
                    height = 240,
                    byteSize = bytes.size,
                    sha256 = "a".repeat(64),
                    createdAt = 1234L,
                )
            },
        )

        val out = tool.execute(buildJsonObject {
            put("source", "sticker")
            put("sticker_id", "st000007")
        })
        val res = Json.parseToJsonElement((out.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        assertTrue(res["local_only"]!!.jsonPrimitive.boolean)
        assertFalse(res["uploaded_to_market"]!!.jsonPrimitive.boolean)
        assertEquals("st000008", res["id"]!!.jsonPrimitive.content)
        assertEquals("gif", res["format"]!!.jsonPrimitive.content)
        assertTrue(res["animated"]!!.jsonPrimitive.boolean)
        assertTrue(res["market_ready"]!!.jsonPrimitive.boolean)
        assertEquals(MarketStickerLimits.MAX_GIF_UPLOAD_BYTES / 1024, res["market_limit_kb"]!!.jsonPrimitive.int)
        assertTrue(savedBytes != null && savedBytes!!.size <= MarketStickerLimits.MAX_GIF_UPLOAD_BYTES)
        assertEquals(listOf("抱抱", "动图"), savedTags)
    }

    @Test
    fun chatImageSourceRequiresTagsAndValidatesParameters() = runTest {
        val sourceGif = makeOversizedGif()
        val tool = createOrbisStickerCompressTool(
            loadLocalSticker = { null },
            loadChatImage = { sourceGif },
            compress = { raw, maxEdge -> compressGifStickerForMarket(raw, maxEdge = maxEdge) },
            saveToLibrary = { bytes, tags ->
                OrbisSticker("st000009", tags, "gif", 240, 240, bytes.size, "b".repeat(64), 1235L)
            },
        )

        // Missing tags rejected cleanly
        val noTags = Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("source", "chat_image") }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertFalse(noTags["ok"]!!.jsonPrimitive.boolean)
        assertEquals("tags_required", noTags["error"]!!.jsonPrimitive.content)

        // With tags succeeds
        val ok = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("source", "chat_image")
                put("tags", buildJsonArray { add("开心"); add("转圈") })
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(ok["ok"]!!.jsonPrimitive.boolean)
        assertEquals("st000009", ok["id"]!!.jsonPrimitive.content)
    }
}
