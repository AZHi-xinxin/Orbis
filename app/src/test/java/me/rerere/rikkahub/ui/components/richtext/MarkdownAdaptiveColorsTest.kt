package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownAdaptiveColorsTest {

    @Test
    fun lightModeDarkPrimaryInsideDarkBubbleIsLiftedForHighContrast() {
        val lightModePrimary = Color(0xFF2B4C7E) // typical light-theme deep blue
        val darkBubbleContent = Color(0xFFF3F6FA) // light text on dark navy bubble
        val adapted = resolveAdaptiveMarkdownAccent(lightModePrimary, darkBubbleContent)
        assertTrue(
            "Expected lifted accent luminance >= 0.58f, got ${adapted.luminance()}",
            adapted.luminance() >= 0.58f,
        )
        assertEquals(lightModePrimary.alpha, adapted.alpha, 0.0001f)
    }

    @Test
    fun darkModeBrightPrimaryInsideLightBubbleIsDeepenedForReadability() {
        val darkModePrimary = Color(0xFFB7D2FF) // pastel light blue from dark theme
        val lightBubbleContent = Color(0xFF1C2329) // dark text on light bubble
        val adapted = resolveAdaptiveMarkdownAccent(darkModePrimary, lightBubbleContent)
        assertTrue(
            "Expected deepened accent luminance <= 0.25f, got ${adapted.luminance()}",
            adapted.luminance() <= 0.25f,
        )
        assertEquals(darkModePrimary.alpha, adapted.alpha, 0.0001f)
    }

    @Test
    fun matchingThemePolaritiesKeepOriginalPrimaryUnchanged() {
        val lightPrimary = Color(0xFF2B4C7E)
        val darkText = Color(0xFF1A1C1E)
        assertEquals(lightPrimary, resolveAdaptiveMarkdownAccent(lightPrimary, darkText))

        val darkPrimary = Color(0xFFA8C7FA)
        val lightText = Color(0xFFE6E8EC)
        assertEquals(darkPrimary, resolveAdaptiveMarkdownAccent(darkPrimary, lightText))
    }
}
