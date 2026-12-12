package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

class OrbisChatHeaderLayoutTest {
    // Dev363 entry sizes, also retained by Dev365's actual controls.
    private val entries = listOf(44, 40, 40, 48, 48, 48, 48)
        .map { OrbisChatHeaderSize(it, it) }

    private fun scaled(actions: List<OrbisChatHeaderSize>, scale: Float) = actions.map {
        OrbisChatHeaderSize(ceil(it.width * scale).toInt(), ceil(it.height * scale).toInt())
    }

    private fun checkSingleRow(width: Int, title: OrbisChatHeaderSize, actions: List<OrbisChatHeaderSize>,
        result: OrbisChatHeaderArrangement) {
        val rects = (listOf(title) + actions).zip(listOf(result.title) + result.actions).map { (size, at) ->
            assertTrue("Every slot shares the row's vertical centre",
                abs(at.y + size.height / 2f - result.height / 2f) <= .5f)
            intArrayOf(at.x, at.y, at.x + size.width, at.y + size.height)
        }
        rects.forEach { bounds ->
            assertTrue(bounds[0] >= 0 && bounds[1] >= 0)
            assertTrue(bounds[2] <= width && bounds[3] <= result.height)
        }
        for (left in rects.indices) for (right in left + 1 until rects.size) {
            val a = rects[left]; val b = rects[right]
            assertTrue("Header slots $left and $right overlap", a[2] <= b[0] || b[2] <= a[0])
        }
        if (actions.isNotEmpty()) assertEquals(width, result.actions.last().x + actions.last().width)
    }

    private fun horizontalGaps(title: OrbisChatHeaderSize, actions: List<OrbisChatHeaderSize>,
        result: OrbisChatHeaderArrangement): List<Int> = actions.indices.map { index ->
        result.actions[index].x - if (index == 0) title.width
            else result.actions[index - 1].x + actions[index - 1].width
    }

    @Test fun reported400DpPhoneKeepsOriginalControlSizesAndSingleRow() {
        // Read-only device metrics: 1200px / density 3, fontScale 1; two 10dp margins.
        val width = 1140
        val actions = entries.map { OrbisChatHeaderSize(it.width * 3, it.height * 3) }
        val title = OrbisChatHeaderSize(186, 144)
        assertEquals(1f, orbisChatHeaderActionScale(width - title.width, actions.map { it.width }))
        val result = arrangeOrbisChatHeader(width, title, actions, 156)
        assertEquals(156, result.height)
        checkSingleRow(width, title, actions, result)
    }

    @Test fun fullThreeCharacterNameKeepsItsFontAndPaddingAcrossWidthsDensitiesAndFontSizes() {
        for (phoneWidth in listOf(260, 320, 360, 400, 420, 720)) {
            for (density in listOf(1f, 1.5f, 2f, 3f)) for (fontScale in listOf(1f, 1.6f, 2f)) {
                val width = ((phoneWidth - 20) * density).roundToInt()
                val natural = entries.map {
                    OrbisChatHeaderSize((it.width * density).roundToInt(), (it.height * density).roundToInt())
                }
                // Three CJK glyphs at 14sp, with the original unscaled 10dp padding on each side.
                val nameWidth = (14f * "沈止戈".length * fontScale * density).roundToInt()
                val naturalTitleWidth = nameWidth + (20 * density).roundToInt()
                assertTrue("The complete name fits before actions are sized", naturalTitleWidth <= width / 2)
                val title = OrbisChatHeaderSize(
                    naturalTitleWidth,
                    (maxOf(48f, 34f * fontScale + 10f) * density).roundToInt(),
                )
                val scale = orbisChatHeaderActionScale(width - title.width, natural.map { it.width })
                val actions = scaled(natural, scale)
                val rowHeight = (52 * density).roundToInt()
                val result = arrangeOrbisChatHeader(width, title, actions, rowHeight)
                assertTrue(scale > 0f && scale <= 1f)
                assertEquals(maxOf(rowHeight, title.height, actions.maxOf { it.height }), result.height)
                assertEquals("The original padding remains outside the complete name",
                    nameWidth, title.width - (20 * density).roundToInt())
                checkSingleRow(width, title, actions, result)
                val gaps = horizontalGaps(title, actions, result)
                assertTrue(gaps.max() - gaps.min() <= 1)
            }
        }
    }

    @Test fun actionCountAndLargeFramesDoNotTakeWidthFromTheNaturalName() {
        val width = 300
        val title = OrbisChatHeaderSize(104, 78) // 14sp × 3 glyphs × fontScale 2 + 20dp.
        val groups = listOf(entries, entries.drop(2), entries + List(5) { OrbisChatHeaderSize(80, 80) })
        for (natural in groups) {
            val scale = orbisChatHeaderActionScale(width - title.width, natural.map { it.width })
            val actions = scaled(natural, scale)
            val result = arrangeOrbisChatHeader(width, title, actions, 52)
            assertEquals(104, title.width)
            assertEquals(78, title.height)
            checkSingleRow(width, title, actions, result)
        }
    }

    @Test fun longTitleCanUseHalfTheRowAndActionsFitItsRemainder() {
        for (width in listOf(240, 300, 340, 380, 400, 700)) {
            val title = OrbisChatHeaderSize(width / 2, 78)
            val scale = orbisChatHeaderActionScale(width - title.width, entries.map { it.width })
            val actions = scaled(entries, scale)
            val result = arrangeOrbisChatHeader(width, title, actions, 52)
            assertEquals(78, result.height)
            checkSingleRow(width, title, actions, result)
        }
    }

    @Test fun wideViewportSpreadsFreeSpaceEvenlyBetweenTitleAndEveryAction() {
        val title = OrbisChatHeaderSize(62, 48)
        val result = arrangeOrbisChatHeader(700, title, entries, 52)
        val gaps = horizontalGaps(title, entries, result)
        assertEquals(listOf(46, 46, 46, 46, 46, 46, 46), gaps)
        checkSingleRow(700, title, entries, result)
    }

    @Test fun unevenExtraPixelsDoNotAccumulateAtTheFinalButton() {
        val title = OrbisChatHeaderSize(62, 48)
        for (width in 378..391) {
            val result = arrangeOrbisChatHeader(width, title, entries, 52)
            val gaps = horizontalGaps(title, entries, result)
            assertEquals(width - title.width - entries.sumOf { it.width }, gaps.sum())
            assertTrue(gaps.max() - gaps.min() <= 1)
            checkSingleRow(width, title, entries, result)
        }
    }

    @Test fun compactionAccountsForEveryRoundedPixelAndUsesLargestFittingScale() {
        val widths = entries.map { it.width }
        for (available in 0..315) {
            val scale = orbisChatHeaderActionScale(available, widths)
            assertTrue(scale in 0f..<1f)
            assertTrue(widths.sumOf { ceil(it * scale).toInt() } <= available)
            assertTrue("A materially larger scale exceeds available width $available",
                widths.sumOf { ceil(it * (scale + .0001f)).toInt() } > available)
        }
        assertEquals(1f, orbisChatHeaderActionScale(316, widths))
        assertEquals(1f, orbisChatHeaderActionScale(1000, widths))
    }

    @Test fun shrinkingAvailableWidthCompactsContinuouslyWithoutChangingRows() {
        val title = OrbisChatHeaderSize(50, 48)
        var previousScale = 1f
        for (width in 400 downTo 100) {
            val scale = orbisChatHeaderActionScale(width - title.width, entries.map { it.width })
            assertTrue(scale <= previousScale)
            val actions = scaled(entries, scale)
            val result = arrangeOrbisChatHeader(width, title, actions, 52)
            assertEquals(52, result.height)
            checkSingleRow(width, title, actions, result)
            previousScale = scale
        }
        assertTrue("There is no 75% floor that forces another row", previousScale < .75f)
    }

    @Test fun tallThemedMeterScalesWidthAndHeightWithTheOtherControls() {
        val natural = entries.mapIndexed { index, item ->
            if (index == 4) OrbisChatHeaderSize(96, 112) else item
        }
        val width = 300
        val title = OrbisChatHeaderSize(104, 96)
        val scale = orbisChatHeaderActionScale(width - title.width, natural.map { it.width })
        val actions = scaled(natural, scale)
        natural.zip(actions).forEach { (before, after) ->
            assertTrue(after.width >= before.width * scale && after.width < before.width * scale + 1f)
            assertTrue(after.height >= before.height * scale && after.height < before.height * scale + 1f)
        }
        val result = arrangeOrbisChatHeader(width, title, actions, 52)
        assertEquals(96, result.height)
        checkSingleRow(width, title, actions, result)
    }

    @Test fun hiddenEntriesReleaseWidthAndRemainingEntriesSpreadEvenly() {
        val title = OrbisChatHeaderSize(62, 48)
        val actions = entries.filterIndexed { index, _ -> index != 0 && index != 3 }
        assertEquals(1f, orbisChatHeaderActionScale(300 - title.width, actions.map { it.width }))
        val result = arrangeOrbisChatHeader(300, title, actions, 52)
        val gaps = horizontalGaps(title, actions, result)
        assertEquals(5, result.actions.size)
        assertTrue(gaps.min() > 0 && gaps.max() - gaps.min() <= 1)
        checkSingleRow(300, title, actions, result)
    }

    @Test fun noActionsAndZeroViewportHaveDefinedSingleRowGeometry() {
        assertEquals(1f, orbisChatHeaderActionScale(0, emptyList()))
        assertEquals(1f, orbisChatHeaderActionScale(0, listOf(0, 0)))
        val title = OrbisChatHeaderSize(300, 80)
        val titleOnly = arrangeOrbisChatHeader(300, title, emptyList(), 52)
        assertEquals(80, titleOnly.height)
        assertTrue(titleOnly.actions.isEmpty())
        checkSingleRow(300, title, emptyList(), titleOnly)
        val scale = orbisChatHeaderActionScale(0, entries.map { it.width })
        assertEquals(0f, scale)
        val zeroActions = scaled(entries, scale)
        val zeroTitle = OrbisChatHeaderSize(0, 48)
        val zero = arrangeOrbisChatHeader(0, zeroTitle, zeroActions, 52)
        assertEquals(52, zero.height)
        checkSingleRow(0, zeroTitle, zeroActions, zero)
    }

    @Test fun oneActionUsesTheAvailableEndWithoutAnExtraTrailingGap() {
        val title = OrbisChatHeaderSize(62, 48)
        val actions = listOf(OrbisChatHeaderSize(48, 48))
        val result = arrangeOrbisChatHeader(300, title, actions, 52)
        assertEquals(252, result.actions.single().x)
        checkSingleRow(300, title, actions, result)
    }
}
