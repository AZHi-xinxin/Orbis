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

    @Test
    fun springFestivalMathHelpersStayFiniteAndBoundedAcrossExtremeInputs() {
        val extreme = listOf(
            -1f, -0.001f, 0f, 0.1f, 0.22f, 0.26f, 0.36f, 0.56f, 0.74f, 0.999999f, 1f, 1.5f,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        )
        for (t in extreme) {
            val db = doubleBangTimeline(t)
            assertTrue(db.groundFlash.isFinite() && db.groundFlash in 0f..1f)
            assertTrue(db.launchProgress.isFinite() && db.launchProgress in 0f..1f)
            assertTrue(db.airBurstProgress.isFinite() && db.airBurstProgress in 0f..1f)
            assertTrue(db.shakeX.isFinite())

            for (lane in 0..2) {
                val pt = skyRocketTrajectory(t, lane)
                assertTrue(pt.x.isFinite() && pt.x in 0f..1f)
                assertTrue(pt.y.isFinite() && pt.y in 0f..1f)
            }

            val sp = sparklerTracePoint(t)
            assertTrue(sp.x.isFinite() && sp.x in 0f..1f)
            assertTrue(sp.y.isFinite() && sp.y in 0f..1f)
        }

        // Verify two-stage progression of doubleBangTimeline (ground bang -> ascent -> air burst)
        assertEquals(0f, doubleBangTimeline(0.10f).groundFlash, 1e-6f)
        assertTrue(doubleBangTimeline(0.25f).groundFlash > 0.5f)
        assertEquals(0f, doubleBangTimeline(0.25f).airBurstProgress, 1e-6f)
        assertTrue(doubleBangTimeline(0.42f).launchProgress in 0.4f..0.95f)
        assertEquals(1f, doubleBangTimeline(0.60f).launchProgress, 1e-6f)
        assertTrue(doubleBangTimeline(0.78f).airBurstProgress in 0.45f..0.55f)
    }
}
