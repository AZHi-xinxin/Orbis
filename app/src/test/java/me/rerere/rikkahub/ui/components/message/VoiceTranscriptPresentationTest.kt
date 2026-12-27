package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.graphics.Color
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.orbis.theme.ThemeBubble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTranscriptPresentationTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `legacy appearance json defaults to bare auto-contrast transcript without crashing`() {
        val decoded = json.decodeFromString(OrbisAppearance.serializer(), """{"bubbleOpacity":0.9}""")
        assertNull(decoded.voiceTranscriptTextColor)
        assertEquals(0f, decoded.voiceTranscriptCardOpacity, 0.0001f)
    }

    @Test
    fun `white text from dark voice bubble auto-adapts on solid light page when bare`() {
        val darkVoiceBubble = ThemeBubble(bg = "#1D3C2D", text = "#FFFFFF")
        val spec = resolveVoiceTranscriptPresentation(
            appearance = OrbisAppearance(),
            voiceBubble = darkVoiceBubble,
            proseBubble = darkVoiceBubble,
            panelColor = Color(0xFFF6EFE2),
            pageColor = Color(0xFFFAF6EE),
            fallbackInk = Color(0xFF222222),
            overWallpaper = false,
        )
        assertNull(spec.cardBackgroundColor)
        assertTrue(spec.autoContrastAdjusted)
        assertTrue(orbisColorContrastRatio(spec.textColor, Color(0xFFFAF6EE)) >= 3.8)
    }

    @Test
    fun `optional light backing card enforces contrast and respects explicit user text color`() {
        val darkVoiceBubble = ThemeBubble(bg = "#1D3C2D", text = "#FFFFFF")
        // 1. Backing card enabled (0.72f) with dark bubble bg keeps high-contrast white text without overriding
        val cardSpec = resolveVoiceTranscriptPresentation(
            appearance = OrbisAppearance(voiceTranscriptCardOpacity = 0.72f),
            voiceBubble = darkVoiceBubble,
            proseBubble = darkVoiceBubble,
            panelColor = Color(0xFFF6EFE2),
            pageColor = Color(0xFFFAF6EE),
            fallbackInk = Color(0xFF222222),
            overWallpaper = true,
        )
        assertNotNull(cardSpec.cardBackgroundColor)
        assertEquals(0.72f, cardSpec.cardAlpha, 0.001f)
        assertFalse(cardSpec.autoContrastAdjusted)
        assertEquals(Color.White, cardSpec.textColor)

        // 2. Clashing white text on light panel backing card auto-switches to dark ink
        val clashCard = resolveVoiceTranscriptPresentation(
            appearance = OrbisAppearance(voiceTranscriptCardOpacity = 0.80f),
            voiceBubble = null,
            proseBubble = null,
            panelColor = Color(0xFFF7F2E7),
            pageColor = Color(0xFFF7F2E7),
            fallbackInk = Color.White,
            overWallpaper = true,
        )
        assertNotNull(clashCard.cardBackgroundColor)
        assertTrue(clashCard.autoContrastAdjusted)
        assertTrue(orbisColorContrastRatio(clashCard.textColor, Color(0xFFF7F2E7)) >= 3.8)

        // 3. Explicit user-selected color always wins over theme & auto-contrast
        val customGold = 0xFFD4A017.toInt()
        val customSpec = resolveVoiceTranscriptPresentation(
            appearance = OrbisAppearance(
                voiceTranscriptTextColor = customGold,
                voiceTranscriptCardOpacity = 0.65f,
            ),
            voiceBubble = darkVoiceBubble,
            proseBubble = darkVoiceBubble,
            panelColor = Color(0xFFF6EFE2),
            pageColor = Color(0xFFFAF6EE),
            fallbackInk = Color(0xFF222222),
            overWallpaper = true,
        )
        assertFalse(customSpec.autoContrastAdjusted)
        assertEquals(Color(customGold), customSpec.textColor)
        assertNotNull(customSpec.cardBackgroundColor)
    }

    @Test
    fun `normalization clamps card opacity and enforces opaque alpha on custom color`() {
        val normalized = OrbisAppearance(
            voiceTranscriptTextColor = 0x00112233,
            voiceTranscriptCardOpacity = 1.8f,
        ).normalized()
        assertEquals(0xFF112233.toInt(), normalized.voiceTranscriptTextColor)
        assertEquals(1f, normalized.voiceTranscriptCardOpacity, 0.0001f)

        val nanNormalized = OrbisAppearance(voiceTranscriptCardOpacity = Float.NaN).normalized()
        assertEquals(0f, nanNormalized.voiceTranscriptCardOpacity, 0.0001f)
    }
}
