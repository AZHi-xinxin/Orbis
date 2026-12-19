package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisFullscreenEffectMathTest {

    @Test
    fun hugCloseFactorStaysFiniteAtFloatPiBoundaryAndExtremeInputs() {
        val samples = listOf(
            -1f, -0.0001f, 0f, 0.001f, 0.25f, 0.5f, 0.75f,
            0.999f, 0.999999f, 0.99999994f, 1.0f, 1.0001f, 2f,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        )
        for (t in samples) {
            val value = hugCloseFactor(t)
            assertTrue("Expected finite hugCloseFactor for t=$t, got $value", value.isFinite())
            assertTrue("Expected value in 0..1 for t=$t, got $value", value in 0f..1f)
        }
        assertEquals(0f, hugCloseFactor(0f), 1e-6f)
        assertEquals(1f, hugCloseFactor(0.5f), 1e-5f)
        assertEquals(0f, hugCloseFactor(1f), 1e-6f)
    }

    @Test
    fun safeEffectAlphaRejectsNaNAndInfinityAndClampsRange() {
        assertEquals(0f, safeEffectAlpha(Float.NaN), 0f)
        assertEquals(0f, safeEffectAlpha(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, safeEffectAlpha(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(0f, safeEffectAlpha(-0.5f), 0f)
        assertEquals(0.32f, safeEffectAlpha(0.9f, max = 0.32f), 1e-6f)
        assertEquals(0.25f, safeEffectAlpha(0.25f, max = 0.7f), 1e-6f)
    }
}
