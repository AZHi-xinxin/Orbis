package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

/** Synthetic UI only: no stores, real conversations, tool execution or network. */
class DiffViewWidthDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun oldIntrinsicWidthNodeRejectsReportedWidthBeforeChildMeasure() {
        // Exercise the original Compose width(IntrinsicSize.Max) node in isolation.
        // No failed layout node is attached to a live tree or measured a second time.
        // This is the reported fixed-width construction, not a claim to reproduce
        // the complete original Scroll/Lookahead screen or its user content.
        val element = Modifier.width(IntrinsicSize.Max)
            .foldIn(emptyList<Modifier.Element>()) { elements, next -> elements + next }
            .single() as ModifierNodeElement<*>
        val widthNode = element.create()
        val intrinsic = widthNode as LayoutModifierNode
        val scope = object : MeasureScope {
            override val density = 1f
            override val fontScale = 1f
            override val layoutDirection = LayoutDirection.Ltr
        }
        var intrinsicReads = 0
        var childMeasures = 0
        val child = object : Measurable {
            override val parentData: Any? = null
            override fun minIntrinsicWidth(height: Int) = 561100
            override fun maxIntrinsicWidth(height: Int): Int {
                intrinsicReads++
                return 561100
            }
            override fun minIntrinsicHeight(width: Int) = 16
            override fun maxIntrinsicHeight(width: Int) = 16
            override fun measure(constraints: Constraints): Placeable {
                childMeasures++
                throw AssertionError("Legacy width must fail before measuring its child")
            }
        }
        assertFalse(widthNode.isAttached)
        val error = assertThrows(IllegalArgumentException::class.java) {
            with(intrinsic) {
                scope.measure(child, Constraints(maxWidth = Constraints.Infinity, maxHeight = 480))
            }
        }
        assertEquals("Can't represent a width of 561100 and height of 0 in Constraints", error.message)
        assertTrue(error.stackTrace.any { it.className.contains("IntrinsicWidthNode") })
        assertEquals(1, intrinsicReads)
        assertEquals(0, childMeasures)
        assertFalse(widthNode.isAttached)
    }

    @Test fun longDiffWrapsWithoutLosingTextAndTailRemainsReachableInLookahead() {
        val line = "+" + "W".repeat(100_000) + "SYNTHETIC_END"
        lateinit var vertical: androidx.compose.foundation.ScrollState
        lateinit var scope: CoroutineScope
        compose.setContent {
            // High-density + large text verifies the bound is pixels, not dp.
            CompositionLocalProvider(LocalDensity provides Density(3f, 1.6f)) {
                MaterialTheme {
                    vertical = rememberScrollState()
                    scope = rememberCoroutineScope()
                    LookaheadScope {
                        Box(Modifier.size(240.dp, 400.dp).testTag("viewport")) {
                            Column(Modifier.fillMaxWidth().verticalScroll(vertical)) {
                                DiffView("--- before\n+++ after\n@@ -1 +1 @@\n$line",
                                    Modifier.fillMaxWidth().testTag("diff"))
                                Text("AFTER_DIFF_TAIL")
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("diff").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(line).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val text = layouts.single()
        assertEquals(line, text.layoutInput.text.text)
        assertTrue("Long line must wrap instead of being clipped", text.lineCount > 1)
        assertEquals(line.length, text.getLineEnd(text.lineCount - 1, visibleEnd = false))
        assertFalse("All of the source text must be laid out", text.hasVisualOverflow)
        assertTrue(text.size.width in 1..8190)
        val horizontal = compose.onNodeWithTag("diff").fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(horizontal.maxValue() > 0f)
        compose.onNodeWithTag("diff").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(500f, 0f))
        }
        compose.waitForIdle()
        assertTrue(horizontal.value() > 0f)
        compose.runOnIdle { scope.launch { vertical.scrollTo(vertical.maxValue) } }
        compose.waitForIdle()
        compose.onNodeWithText("AFTER_DIFF_TAIL").assertIsDisplayed()
    }

    @Test fun ordinaryDiffKeepsSingleLineHorizontalScrollAndSummaryLimit() {
        val line = "+" + "readable normal diff ".repeat(45)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                MaterialTheme {
                    LookaheadScope {
                        Box(Modifier.size(320.dp, 480.dp)) {
                            DiffView("--- before\n+++ after\n$line\n-hidden-summary-row",
                                Modifier.fillMaxWidth().testTag("normal-diff"),
                                maxLines = 1, showFileHeader = false)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNodeWithText("… +1 lines").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(line).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(1, layouts.single().lineCount)
        assertEquals(line, layouts.single().layoutInput.text.text)
        val horizontal = compose.onNodeWithTag("normal-diff").fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(horizontal.maxValue() > 0f)
        compose.onNodeWithTag("normal-diff").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(300f, 0f))
        }
        compose.waitForIdle()
        assertTrue(horizontal.value() > 0f)
    }
}
