package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ThemeImageFrameTest {
    private val asset = "a".repeat(64) + ".png"
    @Test fun bordersKeepThicknessForShortAndLongMessagesAndShrinkForTinyControls() {
        for (height in listOf(10f, 80f, 1800f)) {
            val spans = themeFrameSpans(height, .2f, 24f)
            assertEquals(0f, spans.first().start, 0f)
            assertEquals(height, spans.last().end, 0f)
            assertEquals(minOf(24f, height / 2), spans.first().end, 0f)
            spans.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start, 0f) }
            assertTrue(spans.all { it.end > it.start && it.sourceEnd > it.sourceStart })
        }
        assertTrue(themeFrameSpans(0f, .2f, 24f).isEmpty())
    }
    @Test fun insetDecorationsCannotLeaveTheirReservedBand() {
        val sticker=ThemeSticker(asset=asset,size=56,scale=1f,inset=28)
        sticker.validate()
        assertThrows(IllegalArgumentException::class.java) {sticker.copy(inset=29).validate()}
        assertThrows(IllegalArgumentException::class.java) {sticker.copy(inset=-1).validate()}
        assertEquals(sticker,themeJson.decodeFromString<ThemeSticker>(themeJson.encodeToString(sticker)))
    }
    @Test fun frameAssetsRemainOwnerScopedAndCannotSilentlyMixOptics() {
        val surface = ThemeSurface(imageFrame = ThemeImageFrame(asset))
        val body = ThemePackage(name = "纸张", assets = listOf(asset),
            bubbles = ThemeBubbles(assistant = ThemeBubble(imageFrame = surface.imageFrame)),
            chrome = ThemeChrome(sendSurface = surface), interfaceTheme = ThemeInterface(card = surface))
        assertEquals(body, parseTheme(themeJson.encodeToString(body)))
        assertEquals(3, body.assetReferences().size)
        assertThrows(ThemeAssetException::class.java) { body.copy(assets = emptyList()).validate() }
        assertThrows(IllegalArgumentException::class.java) { surface.copy(material = ThemeBubbleMaterial()).validate() }
        assertThrows(IllegalArgumentException::class.java) { surface.copy(texture = ThemeBubbleTexture()).validate() }
        for (frame in listOf(ThemeImageFrame(asset, inset = .5f), ThemeImageFrame(asset, edgeDp = Float.NaN),
            ThemeImageFrame(asset, mode = "url"))) assertThrows(IllegalArgumentException::class.java) { frame.validate() }
        assertNull(parseTheme("""{"name":"旧主题"}""").bubbles.assistant.imageFrame)
        assertNull(ThemeChrome(surface = surface).surfaceFor("send"))
    }
}
