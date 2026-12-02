package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SafeDecorationBoxDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun exactHeightKeepsContentAndCanScrollToTail() {
        val height = AtomicInteger()
        val overlayMeasures = AtomicInteger()
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                MaterialTheme {
                    state = rememberLazyListState(); scope = rememberCoroutineScope()
                    LazyColumn(Modifier.size(833.dp, 500.dp).testTag("viewport"), state = state) {
                        item {
                            SafeDecorationBox(Modifier.fillMaxWidth().onSizeChanged { height.set(it.height) },
                                oversizedBackground = Color(0xFF123456)) {
                                Layout(content = {}, modifier = Modifier.matchParentSize()) { _, constraints ->
                                    overlayMeasures.incrementAndGet()
                                    layout(constraints.maxWidth, constraints.maxHeight) {}
                                }
                                TallContent(514102, "exact-full-tail")
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(514102, height.get())
        assertEquals(0, overlayMeasures.get())
        val pixels = compose.onNodeWithTag("viewport").captureToImage().toPixelMap()
        assertEquals(Color(0xFF123456).red, pixels[pixels.width / 2, pixels.height / 2].red, .02f)
        compose.runOnIdle { scope.launch { state.scrollToItem(0, 514102 - 200) } }
        compose.waitForIdle()
        compose.onNodeWithText("exact-full-tail").assertIsDisplayed()
        assertEquals(514102, height.get())
    }

    @Test fun ordinaryOverlayAlignmentAndMinimumsMatchBoxInRtl() {
        val propagate = mutableStateOf(false)
        val observed = mutableMapOf<String, Constraints>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalLayoutDirection provides LayoutDirection.Rtl) {
                Column {
                Row {
                    @Composable fun BoxScope.Children(prefix: String) {
                        Layout(content = {}, modifier = Modifier.align(Alignment.BottomStart).testTag("$prefix-content")) { _, constraints ->
                            observed["$prefix-content"] = constraints
                            layout(constraints.constrainWidth(25), constraints.constrainHeight(20)) {}
                        }
                        Layout(content = {}, modifier = Modifier.matchParentSize().testTag("$prefix-overlay")) { _, constraints ->
                            observed["$prefix-overlay"] = constraints
                            layout(constraints.maxWidth, constraints.maxHeight) {}
                        }
                        for (order in 0..1) {
                            val mixed = if (order == 0) Modifier.align(Alignment.BottomEnd).matchParentSize()
                                else Modifier.matchParentSize().align(Alignment.BottomEnd)
                            Layout(content = {}, modifier = mixed.testTag("$prefix-mixed-$order")) { _, constraints ->
                                observed["$prefix-mixed-$order"] = constraints
                                layout(constraints.constrainWidth(12), constraints.constrainHeight(9)) {}
                            }
                        }
                    }
                    Box(Modifier.size(140.dp, 110.dp).testTag("old"), contentAlignment = Alignment.Center,
                        propagateMinConstraints = propagate.value) { Children("old") }
                    SafeDecorationBox(Modifier.size(140.dp, 110.dp).testTag("safe"), contentAlignment = Alignment.Center,
                        propagateMinConstraints = propagate.value) { Children("safe") }
                }
                for ((id, intrinsic) in listOf("min" to IntrinsicSize.Min, "max" to IntrinsicSize.Max)) {
                    Row {
                        @Composable fun BoxScope.IntrinsicChildren() {
                            Text("same intrinsic content")
                            Spacer(Modifier.matchParentSize().size(700.dp))
                        }
                        Box(Modifier.width(intrinsic).height(intrinsic).testTag("old-$id")) { IntrinsicChildren() }
                        SafeDecorationBox(Modifier.width(intrinsic).height(intrinsic).testTag("safe-$id")) { IntrinsicChildren() }
                    }
                }
                }
            }
        }
        for (value in listOf(false, true)) {
            compose.runOnIdle { propagate.value = value }
            compose.waitForIdle()
            assertEquals(observed["old-content"], observed["safe-content"])
            assertEquals(Constraints.fixed(140, 110), observed["safe-overlay"])
            assertEquals(observed["old-overlay"], observed["safe-overlay"])
            for (order in 0..1) assertEquals(observed["old-mixed-$order"], observed["safe-mixed-$order"])
            for (id in listOf("min", "max")) {
                val old = compose.onNodeWithTag("old-$id").fetchSemanticsNode().boundsInRoot
                val safe = compose.onNodeWithTag("safe-$id").fetchSemanticsNode().boundsInRoot
                assertEquals(old.width, safe.width, .1f)
                assertEquals(old.height, safe.height, .1f)
            }
            val a = compose.onNodeWithTag("old").fetchSemanticsNode().boundsInRoot
            val b = compose.onNodeWithTag("safe").fetchSemanticsNode().boundsInRoot
            val ac = compose.onNodeWithTag("old-content").fetchSemanticsNode().boundsInRoot
            val bc = compose.onNodeWithTag("safe-content").fetchSemanticsNode().boundsInRoot
            assertEquals(ac.left - a.left, bc.left - b.left, .1f)
            assertEquals(ac.top - a.top, bc.top - b.top, .1f)
            if (!value) { assertEquals(115f, bc.left - b.left, .1f); assertEquals(90f, bc.top - b.top, .1f) }
        }
    }

    @Test fun themedMarkdownWithTravelStickerKeepsItsFullTail() {
        val measured = AtomicInteger()
        val source = "段落。\n\n".repeat(520) + "唯一完整末尾标记"
        val sticker = ThemeSticker(size = 16,
            drawing = ThemeDrawing(layers = listOf(ThemeVectorLayer(path = "M0 0 L100 0 L100 100 L0 100 Z", fill = "#FFFFFF"))),
            travel = ThemeMotion(frames = listOf(ThemeKeyframe(0f), ThemeKeyframe(1f, x = -100f))))
        sticker.validate()
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalSettings provides Settings()) {
                MaterialTheme {
                    state = rememberLazyListState(); scope = rememberCoroutineScope()
                    LazyColumn(Modifier.size(833.dp, 500.dp), state = state) {
                        item {
                            OrbisThemedBubble(false, ThemeBubble(bg = "#123456", text = "#FFFFFF", padding = 0,
                                maxWidthRatio = 1f, stickers = listOf(sticker)),
                                Modifier.fillMaxWidth().onSizeChanged { measured.set(it.height) }) {
                                // Actual Markdown paragraphs sum past the failing finite constraint size.
                                // Large line spacing keeps this synthetic fixture small and readable to tests.
                                MarkdownBlock(source, style = TextStyle(fontSize = 12.sp, lineHeight = 1024.sp))
                                Text("after-markdown-tail", Modifier.testTag("after-markdown-tail"))
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(30_000) { measured.get() > 514102 }
        compose.runOnIdle { scope.launch { state.scrollToItem(0, measured.get() - 250) } }
        compose.waitForIdle()
        compose.onNodeWithTag("after-markdown-tail").assertIsDisplayed()
        // Projection never replaces or shortens source, and the final actual Markdown node remains.
        assertTrue(source.endsWith("唯一完整末尾标记"))
        compose.onNodeWithText("唯一完整末尾标记").performScrollTo().assertIsDisplayed()
    }

    @Composable private fun TallContent(height: Int, tail: String) {
        Layout(content = { Text("synthetic head", color = Color.White); Text(tail, color = Color.White) },
            modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
            val children = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0, maxHeight = 200)) }
            layout(constraints.maxWidth, height) {
                children.first().place(0, 0)
                children.last().place(0, height - children.last().height)
            }
        }
    }
}
