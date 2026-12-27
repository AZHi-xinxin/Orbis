package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.graphics.Color
import kotlinx.datetime.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class VoiceNoteFavoritePresentationTest {
    @Test fun titleUsesMessageTimeWithoutTranscriptOrCurrentTime() {
        assertEquals("语音条 2024-02-29 03:07", voiceNoteFavoriteTitle(LocalDateTime(2024, 2, 29, 3, 7, 58)))
        assertEquals("语音条 2026-11-29 23:59", voiceNoteFavoriteTitle(LocalDateTime(2026, 11, 29, 23, 59)))
    }

    @Test fun knownMissingFileIsActionableButArbitraryExceptionDataIsNeverDisplayed() {
        assertTrue(voiceNoteFavoriteError(IllegalStateException("voice_favorite_source_missing")).contains("原音频已不在本机"))
        val unsafe = "/private/synthetic/person-name.wav token=synthetic-secret"
        val result = voiceNoteFavoriteError(java.io.IOException(unsafe))
        assertFalse(result.contains(unsafe))
        assertFalse(result.contains("person-name"))
        assertFalse(result.contains("synthetic-secret"))
        assertEquals(result, voiceNoteFavoriteError(IllegalStateException()))
    }

    @Test fun humanThoughtInkFollowsUserBubbleForegroundWithReadableAlphaFloor() {
        val darkUserInk = Color(0xFF1F2328)
        val resolved = resolveHumanThoughtInk(bodyInk = darkUserInk, alpha = 0.20f)
        assertEquals(darkUserInk.red, resolved.red, 0.001f)
        assertEquals(darkUserInk.green, resolved.green, 0.001f)
        assertEquals(darkUserInk.blue, resolved.blue, 0.001f)
        assertEquals(0.62f, resolved.alpha, 0.005f)

        val fallbackAlpha = resolveHumanThoughtInk(bodyInk = darkUserInk, alpha = Float.NaN)
        assertEquals(0.78f, fallbackAlpha.alpha, 0.005f)

        val highAlpha = resolveHumanThoughtInk(bodyInk = darkUserInk, alpha = 0.90f)
        assertEquals(0.90f, highAlpha.alpha, 0.005f)
    }

    @Test fun voiceTranscriptTypographyScalesIndependentlyWithinSafeBounds() {
        val normal = computeVoiceTranscriptTypography(baseFontSizeSp = 15f, ratio = 1.0f, baseLineHeightSp = 22.5f)
        assertEquals(15f, normal.fontSizeSp, 0.01f)
        assertEquals(22.5f, normal.lineHeightSp, 0.01f)

        val larger = computeVoiceTranscriptTypography(baseFontSizeSp = 15f, ratio = 1.30f, baseLineHeightSp = 22.5f)
        assertEquals(19.5f, larger.fontSizeSp, 0.01f)
        assertEquals(29.25f, larger.lineHeightSp, 0.01f)

        val clampedSmall = computeVoiceTranscriptTypography(baseFontSizeSp = 14f, ratio = 0.10f)
        assertEquals(10f, clampedSmall.fontSizeSp, 0.01f)
        assertTrue(clampedSmall.lineHeightSp >= clampedSmall.fontSizeSp * 1.25f)

        val nonFinite = computeVoiceTranscriptTypography(baseFontSizeSp = Float.NaN, ratio = Float.NaN)
        assertEquals(14f, nonFinite.fontSizeSp, 0.01f)
    }
}
