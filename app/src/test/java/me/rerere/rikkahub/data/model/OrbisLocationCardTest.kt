package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.uuid.Uuid

class OrbisLocationCardTest {

    @Test
    fun createAndReadLocationCardRoundTripsAndFormatsReadableAiText() {
        val card = OrbisLocationCardData(
            title = "三里屯太古里",
            address = "北京市朝阳区三里屯路19号",
            latitude = 39.93341,
            longitude = 116.45512,
            note = "南区门口集合",
            snapshotUrl = "file:///data/user/0/org.orbis.agent.dev/files/orbis_location_snapshots/loc_abc.jpg",
        )
        val part = createOrbisLocationCardPart(card)
        assertTrue(part.isOrbisLocationCard())
        assertTrue(part.text.contains("[位置] 三里屯太古里"))
        assertTrue(part.text.contains("地址：北京市朝阳区三里屯路19号"))
        assertTrue(part.text.contains("坐标：39.93341, 116.45512"))
        assertTrue(part.text.contains("备注：南区门口集合"))

        val parsed = part.readOrbisLocationCard()
        assertNotNull(parsed)
        assertEquals(card, parsed)

        val plainText = UIMessagePart.Text("[位置] 普通文字消息")
        assertFalse(plainText.isOrbisLocationCard())
        assertNull(plainText.readOrbisLocationCard())
    }

    @Test
    fun wgs84ToGcj02ShiftsInsideMainlandChinaAndIsIdentityOutsideChina() {
        // Beijing Tiananmen (inside China) -> GCJ-02 offset should be small but clearly non-zero (~0.001..0.008 deg)
        val (bjLat, bjLng) = wgs84ToGcj02(39.9087, 116.3975)
        assertTrue(isInChinaMapBounds(39.9087, 116.3975))
        assertTrue(abs(bjLat - 39.9087) in 0.0002..0.01)
        assertTrue(abs(bjLng - 116.3975) in 0.0005..0.015)

        // Tokyo (outside China bounds) -> exact identity
        assertFalse(isInChinaMapBounds(35.6812, 139.7671))
        val (tyoLat, tyoLng) = wgs84ToGcj02(35.6812, 139.7671)
        assertEquals(35.6812, tyoLat, 0.0)
        assertEquals(139.7671, tyoLng, 0.0)
    }

    @Test
    fun slippyTileAndPanMathMoveInExpectedDirectionsAndRoundTrip() {
        val lat = 31.2304
        val lng = 121.4737
        val zoom = 16
        val tile = latLngToSlippyTile(lat, lng, zoom)
        assertTrue(tile.tileX > 0 && tile.tileY > 0)
        assertTrue(tile.pixelInTileX in 0f..256f && tile.pixelInTileY in 0f..256f)

        // Dragging map right (+dx) moves center west (lower longitude); dragging down (+dy) moves center north (higher latitude).
        val (pannedLat, pannedLng) = panLatLngByPixels(lat, lng, zoom, dragDxPx = 120.0, dragDyPx = 80.0)
        assertTrue("Expected latitude to increase when dragging map down", pannedLat > lat)
        assertTrue("Expected longitude to decrease when dragging map right", pannedLng < lng)

        // Panning back by (-120, -80) returns accurately to the starting point.
        val (backLat, backLng) = panLatLngByPixels(pannedLat, pannedLng, zoom, dragDxPx = -120.0, dragDyPx = -80.0)
        assertEquals(lat, backLat, 1e-6)
        assertEquals(lng, backLng, 1e-6)
    }

    @Test
    fun chatInputStateKeepsLocationCardAsAttachmentChipAcrossDraftAndEdit() {
        val state = ChatInputState()
        val card = OrbisLocationCardData(
            title = "西湖断桥",
            address = "浙江省杭州市西湖区北山街",
            latitude = 30.2588,
            longitude = 120.1511,
        )
        state.addLocationCard(card)
        assertFalse("Location card alone must make input non-empty", state.isEmpty())
        val sentOnlyCard = state.getContents()
        assertEquals(1, sentOnlyCard.size)
        assertTrue(sentOnlyCard.single().isOrbisLocationCard())

        // Simulate editing a sent message that had both user text and a location card.
        val originalParts = listOf(UIMessagePart.Text("我到这边啦"), createOrbisLocationCardPart(card))
        state.editingMessage = Uuid.random()
        state.setContents(originalParts)
        assertEquals("我到这边啦", state.textContent.text.toString())
        assertEquals(1, state.messageContent.size)
        assertTrue(state.messageContent.single().isOrbisLocationCard())

        // Editing text keeps the location card metadata completely intact.
        state.setMessageText("我刚到西湖这边啦")
        val editedParts = state.getContents()
        assertEquals(2, editedParts.size)
        assertEquals("我刚到西湖这边啦", (editedParts[0] as UIMessagePart.Text).text)
        assertEquals(card, (editedParts[1] as UIMessagePart.Text).readOrbisLocationCard())
    }
}
