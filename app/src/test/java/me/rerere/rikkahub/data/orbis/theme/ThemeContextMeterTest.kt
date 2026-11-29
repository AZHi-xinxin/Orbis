package me.rerere.rikkahub.data.orbis.theme

import org.junit.Assert.*
import org.junit.Test

class ThemeContextMeterTest {
    @Test fun `old packages remain readable and meter is appearance only`() {
        val old=themeJson.decodeFromString<ThemePackage>("""{"name":"old"}""")
        old.validate(); assertNull(old.chrome.contextMeter)
        val meter=ThemeContextMeter(color="#AABBCC",trackColor="#112233",width=2f,cap="round",segments=8)
        val body=old.copy(chrome=ThemeChrome(contextMeter=meter));body.validate()
        assertEquals(meter,themeJson.decodeFromString<ThemePackage>(themeJson.encodeToString(ThemePackage.serializer(),body)).chrome.contextMeter)
    }
    @Test fun `fraction never rounds usage up and unknown has no progress`() {
        assertEquals(emptyList<Pair<Float,Float>>(),meterSegments(null,4,.2f))
        assertEquals(emptyList<Pair<Float,Float>>(),meterSegments(Double.NaN,4,.2f))
        assertTrue(meterSegments(0.0,1,.2f).isEmpty())
        assertEquals(listOf(0f to .2f,.25f to .3f),meterSegments(.3,4,.2f))
        assertEquals(listOf(0f to 1f),meterSegments(2.0,1,.2f))
    }
    @Test fun `paths are bounded single contours with usable geometry`() {
        ThemeContextMeter(path="M 50 5 C 80 5 95 25 95 50 L 50 95 L 5 50 Z").validate()
        listOf(ThemeContextMeter(width=Float.NaN),ThemeContextMeter(segments=65),ThemeContextMeter(opacity=2f),
            ThemeContextMeter(color="red"),ThemeContextMeter(path="M 0 0 M 50 50 L 100 100"),
            ThemeContextMeter(path="M 0 0 L 101 100"),ThemeContextMeter(path="M 0 0")).forEach {
            assertThrows(IllegalArgumentException::class.java) { it.validate() }
        }
    }
    @Test fun `native meter persists without selecting theme and header assets are validated`() {
        val owner="11111111-1111-4111-8111-111111111111"
        val meter=ThemeContextMeter(color="#B8C4D0",opacity=1f)
        val native=ThemeNativeDefinition("silver","#1C1C22",contextMeter=meter).theme(owner)
        assertEquals(meter,native.nativeContextMeter())
        assertNull(native.copy(contextMeterJson="bad").nativeContextMeter())
        val body=ThemePackage(name="header",interfaceTheme=ThemeInterface(header=ThemeSurface(opacity=.2f),dock=ThemeSurface(opacity=.4f)))
        body.validate(); assertEquals(.2f,body.interfaceTheme!!.surfaceFor("header").opacity,0f)
    }
}
