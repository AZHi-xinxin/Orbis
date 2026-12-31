package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisSmallWindowMetricsTest {

    @Test
    fun normalPhoneViewportUsesExactUnscaledMetrics() {
        val m = computeOrbisSmallWindowMetrics(
            viewportWidthDp = 393f,
            viewportHeightDp = 852f,
            embeddedInFloatingWindow = false,
        )
        assertEquals(OrbisSmallWindowMetrics.Normal, m)
        assertFalse(m.isCompact)
        assertEquals(5, m.inputMaxLines)
        assertEquals(72f, m.dockTotalHeightDp, 0.001f)
    }

    @Test
    fun freeformSmallWindowScalesMonotonicallyAndSavesVerticalSpace() {
        val normal = computeOrbisSmallWindowMetrics(393f, 852f, false)
        val medium = computeOrbisSmallWindowMetrics(300f, 440f, false)
        val tiny = computeOrbisSmallWindowMetrics(240f, 320f, false)

        assertTrue(medium.isCompact)
        assertTrue(tiny.isCompact)
        assertTrue(normal.scale > medium.scale && medium.scale > tiny.scale)
        assertTrue(normal.dockTotalHeightDp > medium.dockTotalHeightDp && medium.dockTotalHeightDp > tiny.dockTotalHeightDp)
        assertTrue(normal.sendButtonOuterSizeDp > medium.sendButtonOuterSizeDp && medium.sendButtonOuterSizeDp > tiny.sendButtonOuterSizeDp)
        assertTrue(normal.inputVerticalPaddingDp > medium.inputVerticalPaddingDp && medium.inputVerticalPaddingDp > tiny.inputVerticalPaddingDp)
        assertTrue(normal.topBarRowMinHeightDp > medium.topBarRowMinHeightDp && medium.topBarRowMinHeightDp > tiny.topBarRowMinHeightDp)
        assertTrue(normal.topBarActionMaxScale > medium.topBarActionMaxScale && medium.topBarActionMaxScale > tiny.topBarActionMaxScale)
        assertTrue(normal.chatListHorizontalPaddingDp > medium.chatListHorizontalPaddingDp && medium.chatListHorizontalPaddingDp > tiny.chatListHorizontalPaddingDp)
        assertTrue(normal.chatListVerticalSpacingDp > medium.chatListVerticalSpacingDp && medium.chatListVerticalSpacingDp > tiny.chatListVerticalSpacingDp)
        assertTrue(normal.chatAvatarScale > medium.chatAvatarScale && medium.chatAvatarScale > tiny.chatAvatarScale)
        assertTrue(normal.chatMessageFontScale > medium.chatMessageFontScale && medium.chatMessageFontScale > tiny.chatMessageFontScale)
        assertEquals(3, medium.inputMaxLines)
        assertEquals(2, tiny.inputMaxLines)
        // Tiny window saves substantial bottom dock + input height compared to normal phone.
        assertTrue(normal.dockTotalHeightDp - tiny.dockTotalHeightDp >= 25f)
    }

    @Test
    fun embeddedFloatingWindowAppliesCompactCapAndPreservesDockGeometryInvariants() {
        val floatingTall = computeOrbisSmallWindowMetrics(360f, 620f, embeddedInFloatingWindow = true)
        assertTrue(floatingTall.isCompact)
        assertTrue(floatingTall.scale <= OrbisSmallWindowMetrics.FLOATING_MAX_SCALE + 0.001f)

        val sizes = listOf(
            220f to 240f,
            260f to 340f,
            300f to 440f,
            340f to 520f,
            393f to 852f,
        )
        for ((w, h) in sizes) {
            for (embedded in listOf(false, true)) {
                val m = computeOrbisSmallWindowMetrics(w, h, embedded)
                assertTrue("star must fit inside dock height ($w x $h)", m.dockStarSizeDp < m.dockTotalHeightDp)
                assertTrue("bar must sit below star crown ($w x $h)", m.dockBarHeightDp < m.dockTotalHeightDp)
                assertTrue("center spacer must clear star ($w x $h)", m.dockCenterSpacerWidthDp > m.dockStarSizeDp)
                assertTrue("nav button must fit in bar ($w x $h)", m.dockNavButtonHeightDp <= m.dockBarHeightDp)
                assertTrue("send inner fits outer ($w x $h)", m.sendButtonInnerSizeDp < m.sendButtonOuterSizeDp)
            }
        }
    }

    @Test
    fun invalidViewportFallsBackToNormal() {
        assertEquals(OrbisSmallWindowMetrics.Normal, computeOrbisSmallWindowMetrics(0f, 400f))
        assertEquals(OrbisSmallWindowMetrics.Normal, computeOrbisSmallWindowMetrics(300f, -10f))
        assertEquals(OrbisSmallWindowMetrics.Normal, computeOrbisSmallWindowMetrics(Float.NaN, 500f))
    }
}
