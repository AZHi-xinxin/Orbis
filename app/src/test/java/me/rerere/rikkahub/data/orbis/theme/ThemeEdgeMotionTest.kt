package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ThemeEdgeMotionTest {
    @Test fun arbitraryStickerTravelsAcrossOnlyAvailableBorderAndSurvivesSerialization() {
        val motion = ThemeMotion(durationMs=8000, frames=listOf(ThemeKeyframe(0f,x=0f),ThemeKeyframe(1f,x=100f)))
        val sticker = ThemeSticker(drawing=ThemeDrawing(layers=listOf(ThemeVectorLayer("M10 10 L90 10 L50 80 Z", fill="#005577"))),
            anchor="topStart", travel=motion, audioResponse=ThemeAudioResponse())
        val theme = ThemePackage(name="自由运动",bubbles=ThemeBubbles(voiceAssistant=ThemeBubble(stickers=listOf(sticker))))
        theme.validate(); assertEquals(theme,parseTheme(themeJson.encodeToString(theme))); assertTrue(theme.hasMotion())
        assertEquals(0f,sticker.edgeX(200f,motion.at(0)),0f)
        assertEquals(100f,sticker.edgeX(200f,motion.at(4000)),0f)
        assertEquals(200f,sticker.edgeX(200f,motion.at(8000)),0f)
        assertEquals(0f,sticker.edgeX(-20f,motion.at(8000)),0f)
        assertEquals(200f,sticker.copy(anchor="topEnd").edgeX(200f,motion.at(8000)),0f)
    }
    @Test fun soundResponseIsSilentAtZeroAndBoundedAtFullLevel() {
        val response=ThemeAudioResponse(scale=.5f,y=-8f,rotation=12f,opacity=-.2f)
        response.validate()
        for(level in listOf(0f,Float.NaN)) {
            val frame=response.at(level)
            assertEquals(0f,frame.x,0f);assertEquals(0f,frame.y,0f);assertEquals(0f,frame.rotation,0f)
            assertEquals(1f,frame.scale,0f);assertEquals(1f,frame.opacity,0f)
        }
        assertEquals(1.5f,response.at(100f).scale,0f)
        assertEquals(-8f,response.at(1f).y,0f)
        assertThrows(IllegalArgumentException::class.java) { response.copy(gain=100f).validate() }
        assertThrows(IllegalArgumentException::class.java) { response.copy(scale=Float.NaN).validate() }
    }
}
