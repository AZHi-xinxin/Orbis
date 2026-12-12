package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.data.model.OrbisAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningTypographyTest {
    @Test fun defaultReasoningNeverOutgrowsShrunkProse() {
        // Reproduces user report: shrinking prose via fontSizeRatio (e.g. 50%..85%) or theme scale
        // previously left reasoning hardcoded at 12sp / 14sp, making reasoning larger than prose.
        for (bodySp in listOf(7f, 8.5f, 10f, 11.2f, 12f, 14f, 20f)) {
            val spec = computeReasoningTypography(bodySp, DEFAULT_REASONING_FONT_SIZE_RATIO)
            assertTrue("bodySp=$bodySp -> reasoningBody=${spec.bodySp}", spec.bodySp < bodySp)
            assertTrue("bodySp=$bodySp -> reasoningHeader=${spec.headerSp}", spec.headerSp <= bodySp)
            assertTrue("lineHeight must exceed bodySp", spec.bodyLineHeightSp > spec.bodySp)
        }
    }

    @Test fun reasoningRatioClampsSafelyAndRespondsIndependently() {
        assertEquals(DEFAULT_REASONING_FONT_SIZE_RATIO, normalizeReasoningFontSizeRatio(Float.NaN), 0.0001f)
        assertEquals(DEFAULT_REASONING_FONT_SIZE_RATIO, normalizeReasoningFontSizeRatio(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(MIN_REASONING_FONT_SIZE_RATIO, normalizeReasoningFontSizeRatio(0.1f), 0.0001f)
        assertEquals(MAX_REASONING_FONT_SIZE_RATIO, normalizeReasoningFontSizeRatio(3.0f), 0.0001f)

        val small = computeReasoningTypography(14f, 0.65f)
        val large = computeReasoningTypography(14f, 1.10f)
        assertEquals(14f * 0.65f, small.bodySp, 0.001f)
        assertEquals(14f * 1.10f, large.bodySp, 0.001f)
        assertTrue(small.bodySp < large.bodySp)
    }

    @Test fun reasoningInkSupportsBothBodyDepthAndIndependentColor() {
        val bodyInk = Color(0xFF223344)
        val inherited = resolveReasoningInk(customReasoningColor = null, bodyInk = bodyInk, alpha = 0.72f)
        assertEquals(bodyInk.red, inherited.red, 0.001f)
        assertEquals(bodyInk.green, inherited.green, 0.001f)
        assertEquals(bodyInk.blue, inherited.blue, 0.001f)
        assertEquals(0.72f, inherited.alpha, 0.005f)

        val custom = resolveReasoningInk(customReasoningColor = 0x008899AA, bodyInk = bodyInk, alpha = 0.55f)
        assertEquals(Color(0xFF8899AA).red, custom.red, 0.001f)
        assertEquals(Color(0xFF8899AA).green, custom.green, 0.001f)
        assertEquals(Color(0xFF8899AA).blue, custom.blue, 0.001f)
        assertEquals(0.55f, custom.alpha, 0.005f)
    }

    @Test fun appearanceNormalizesReasoningColorAndAlpha() {
        val normalized = OrbisAppearance(
            reasoningTextColor = 0x00112233,
            reasoningTextAlpha = 0.10f,
        ).normalized()
        assertEquals(0xFF112233.toInt(), normalized.reasoningTextColor)
        assertEquals(0.35f, normalized.reasoningTextAlpha, 0.0001f)

        val nanNormalized = OrbisAppearance(reasoningTextAlpha = Float.NaN).normalized()
        assertEquals(0.72f, nanNormalized.reasoningTextAlpha, 0.0001f)
    }
}
