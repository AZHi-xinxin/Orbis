package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.orbis.OrbisHeaderControlSurface
import me.rerere.rikkahub.ui.pages.orbis.OrbisHeaderIconButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import me.rerere.rikkahub.ui.pages.orbis.community.CommunityEntryButton
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class OrbisChatHeaderLayoutDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Composable private fun Action(id: String) {
        var count by remember { mutableIntStateOf(0) }
        val modifier = Modifier.testTag(id).semantics { stateDescription = count.toString() }
        when (id) {
            "menu", "drawer" -> OrbisHeaderIconButton(onClick = { count++ }, modifier = modifier) { Text("•") }
            "budget" -> OrbisHeaderControlSurface(.75f, shape = CircleShape) {
                Box(modifier.size(48.dp).clickable { count++ }, contentAlignment = Alignment.Center) {
                    Text("360k", fontSize = 7.sp)
                }
            }
            else -> {
                // Production entry widths: body 44dp, web 40dp, music the default IconButton.
                val entryModifier = when (id) {
                    "body" -> modifier.size(44.dp)
                    "web" -> modifier.size(40.dp)
                    "music" -> modifier.size(48.dp)
                    else -> modifier
                }
                Box {
                    IconButton(onClick = { count++ }, modifier = entryModifier) {
                        Box(Modifier.size(if (id == "music") 32.dp else 23.dp), contentAlignment = Alignment.Center) {
                            Text("•")
                        }
                    }
                }
            }
        }
    }

    private class Fixture {
        var width by mutableIntStateOf(400)
        var scale by mutableFloatStateOf(1f)
        var rtl by mutableStateOf(false)
        var bodyVisible by mutableStateOf(true)
        var musicReady by mutableStateOf(true)
        var assistantName by mutableStateOf<String?>(null)
        var windowName by mutableStateOf<String?>(null)
        var unread by mutableIntStateOf(0)
        var communityClicks = 0
        var titleClicks = 0
    }

    private fun show(f: Fixture) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, f.scale),
                LocalLayoutDirection provides if (f.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                MaterialTheme { OrbisVisualTheme {
                    Column(Modifier.width(f.width.dp).background(Color(0xFFF3E9D7)).testTag("scene")) {
                        OrbisChatHeaderLayout(
                            modifier = Modifier.width(f.width.dp).padding(horizontal = 10.dp).testTag("header"),
                            title = {
                                Box(Modifier.heightIn(min = 48.dp).clickable { f.titleClicks++ }.testTag("title"),
                                    contentAlignment = Alignment.CenterStart) {
                                    OrbisHeaderControlSurface(.75f) {
                                        Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                                            Text(f.assistantName ?: "沈止戈",
                                                fontSize = 14.sp, lineHeight = 20.sp,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("name"))
                                            Text(f.windowName ?: "当前会话",
                                                fontSize = 10.sp, lineHeight = 14.sp,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("subtitle"))
                                        }
                                    }
                                }
                            },
                            leadingActions = buildList {
                                if (f.bodyVisible) add(OrbisChatHeaderAction("body") { Action("body") })
                                add(OrbisChatHeaderAction("web") { Action("web") })
                            },
                            trailingActions = listOf(
                                OrbisChatHeaderAction("community") { CommunityEntryButton(f.unread,
                                    { f.communityClicks++ }, Modifier.testTag("community")) },
                                OrbisChatHeaderAction("music") { if (f.musicReady) Action("music") },
                                OrbisChatHeaderAction("budget") { Action("budget") }),
                            navigationActions = listOf(OrbisChatHeaderAction("menu") { Action("menu") },
                                OrbisChatHeaderAction("drawer") { Action("drawer") }),
                        )
                        Text("聊天正文", Modifier.heightIn(min = 120.dp).testTag("chat-content"))
                    }
                } }
            }
        }
    }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().boundsInRoot

    private val actionTags = listOf("body", "web", "community", "music", "budget", "menu", "drawer")

    private fun assertSingleRow() {
        val header = bounds("header")
        val title = bounds("title")
        assertTrue("Title remains visible", title.width > 0f && title.height > 0f)
        assertTrue("Title stays inside the header", title.left >= header.left && title.right <= header.right)
        compose.onNodeWithTag("name", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("subtitle", useUnmergedTree = true).assertIsDisplayed()
        val controls = actionTags.map { tag ->
            compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
            bounds(tag).also {
                assertTrue("$tag retains visible bounds", it.width > 0f && it.height > 0f)
                assertTrue("$tag horizontally inside header", it.left >= header.left && it.right <= header.right)
                assertTrue("$tag vertically inside header", it.top >= header.top && it.bottom <= header.bottom)
            }
        }
        val budget = bounds("budget")
        assertEquals("The budget ring scales equally in both axes", budget.width, budget.height, .1f)
        val actionScale = budget.width / 48f
        assertTrue("Actions fit by scaling down only", actionScale > 0f && actionScale <= 1.001f)
        assertEquals("Body uses the same scale", actionScale, bounds("body").width / 44f, .005f)
        assertEquals("Web uses the same scale", actionScale, bounds("web").width / 40f, .005f)
        assertEquals("Menu uses the same scale", actionScale, bounds("menu").width / 48f, .005f)
        assertEquals("Drawer uses the same scale", actionScale, bounds("drawer").width / 48f, .005f)
        val all = listOf(title) + controls
        for (i in all.indices) for (j in i + 1 until all.size) {
            assertFalse("Header slots $i and $j overlap", all[i].overlaps(all[j]))
        }
        controls.forEach { control ->
            assertTrue("Every control remains beside the title", control.top < title.bottom && control.bottom > title.top)
        }
        assertTrue("Chat starts after the entire header", bounds("chat-content").top >= header.bottom)
    }

    private fun assertEvenGaps(rtl: Boolean, tags: List<String> = actionTags) {
        val row = listOf(bounds("title")) + tags.map(::bounds)
        val gaps = row.zipWithNext { before, after ->
            if (rtl) before.left - after.right else after.left - before.right
        }
        assertTrue("Wide layout distributes available space", gaps.min() > 0f)
        assertTrue("All gaps share the spare width", gaps.max() - gaps.min() <= 1.1f)
        val last = bounds(tags.last())
        val header = bounds("header")
        if (rtl) assertEquals("RTL last action reaches the end", header.left, last.left, .1f)
        else assertEquals("Last action reaches the end", header.right, last.right, .1f)
    }

    private fun touchEveryControl(f: Fixture) {
        fun clickCounts() = actionTags.associateWith { tag ->
            if (tag == "community") f.communityClicks else compose.onNodeWithTag(tag)
                .fetchSemanticsNode().config[SemanticsProperties.StateDescription].toInt()
        }
        for (tag in actionTags) {
            val before = clickCounts()
            // Send pointer input at the displayed bounds, rather than invoking semantics OnClick.
            compose.onNodeWithTag(tag).performTouchInput { click(center) }
            val after = clickCounts()
            for (other in actionTags) {
                assertEquals("Touching $tag updates only its own action", before.getValue(other) + if (tag == other) 1 else 0,
                    after.getValue(other))
            }
        }
    }

    private fun captureScene(width: Int, scale: Float) {
        val image = compose.onNodeWithTag("scene").captureToImage().asAndroidBitmap()
        val file = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
            "orbis-chat-header-$width-$scale.png")
        file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun assertNoVisualClip(layout: TextLayoutResult, label: String) {
        assertFalse("$label is not ellipsized", layout.isLineEllipsized(0))
        assertFalse("$label does not overflow vertically", layout.didOverflowHeight)
        assertTrue("$label fits within measured bounds (${layout.getLineRight(0)} <= ${layout.size.width})",
            layout.getLineRight(0) <= layout.size.width + .5f)
    }

    private fun textLayout(tag: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    @Test fun allPhoneWidthsAndFontSizesKeepEveryControlInOneRow() {
        val f = Fixture()
        show(f)
        for (width in listOf(260, 320, 360, 400, 420, 720)) for (scale in listOf(1f, 1.6f, 2f)) for (unread in listOf(0, 235)) {
            compose.runOnIdle { f.width = width; f.scale = scale; f.unread = unread }
            assertSingleRow()
            if (width >= 400 && scale == 1f) {
                assertEquals(44f, bounds("body").width, .1f)
                assertEquals(40f, bounds("web").width, .1f)
                assertEquals(40f, bounds("community").width, .1f)
            }
            if (width == 720) assertEvenGaps(rtl = false)
            if (unread > 0) {
                compose.onNodeWithTag("community-unread-badge", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText("99+", useUnmergedTree = true).assertIsDisplayed()
            }
            touchEveryControl(f)
            if (unread > 0) captureScene(width, scale)
        }
        compose.runOnIdle { assertEquals(36, f.communityClicks) }
    }

    @Test fun shortAndLongNamesKeepTheirFontSizeAndActionsOnNarrowScreens() {
        val f = Fixture().apply { assistantName = "沈止戈"; unread = 235 }
        show(f)
        for (width in listOf(260, 320, 360, 400, 420)) for (scale in listOf(1f, 1.6f, 2f)) {
            compose.runOnIdle {
                f.width = width; f.scale = scale
                f.assistantName = "沈止戈"; f.windowName = "当前会话"
            }
            assertSingleRow()
            val nameLayout = textLayout("name")
            assertEquals("沈止戈", nameLayout.layoutInput.text.text)
            assertNoVisualClip(nameLayout, "Full name at $width dp / font $scale")
            assertEquals(14.sp, nameLayout.layoutInput.style.fontSize)
            assertEquals("The title itself is not layer-scaled", nameLayout.size.height.toFloat(),
                bounds("name").height, .1f)
            assertEquals(nameLayout.size.width.toFloat(), bounds("name").width, .1f)
            compose.onNodeWithTag("community-unread-badge", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("99+", useUnmergedTree = true).assertIsDisplayed()
            touchEveryControl(f)
            compose.onNodeWithTag("name", useUnmergedTree = true).performTouchInput { click(center) }

            compose.runOnIdle {
                f.assistantName = "这是一段超过手机标题可用空间的很长助手名字"
                f.windowName = "这是一段超过手机标题可用空间的很长窗口名称和备注"
            }
            assertSingleRow()
            for ((tag, fontSize) in listOf("name" to 14.sp, "subtitle" to 10.sp)) {
                val layout = textLayout(tag)
                assertTrue("Overlong $tag ellipsizes at $width dp / font $scale", layout.isLineEllipsized(0))
                assertEquals(fontSize, layout.layoutInput.style.fontSize)
                assertEquals("Overlong $tag is not layer-scaled", layout.size.height.toFloat(), bounds(tag).height, .1f)
                assertEquals(layout.size.width.toFloat(), bounds(tag).width, .1f)
            }
            touchEveryControl(f)
            compose.onNodeWithTag("name", useUnmergedTree = true).performTouchInput { click(center) }
        }
        compose.runOnIdle {
            assertEquals(30, f.titleClicks)
            assertEquals(30, f.communityClicks)
        }
    }

    @Test fun namesAndWindowTitlesGetSpaceBeforeTheIconsAreCompacted() {
        val f = Fixture().apply {
            assistantName = "自定义助手名字"
            windowName = "这里是当前聊天窗口名称"
            unread = 235
        }
        show(f)
        assertSingleRow()
        val nameLayout = textLayout("name")
        val windowLayout = textLayout("subtitle")
        assertEquals(f.assistantName, nameLayout.layoutInput.text.text)
        assertEquals(f.windowName, windowLayout.layoutInput.text.text)
        assertNoVisualClip(nameLayout, "Assistant name")
        assertNoVisualClip(windowLayout, "Window name")
        assertEquals("The title retains the wider text's natural space and its padding",
            maxOf(nameLayout.size.width, windowLayout.size.width).toFloat() + 20f,
            bounds("title").width, .1f)
        assertEquals(14.sp, nameLayout.layoutInput.style.fontSize)
        assertEquals(10.sp, windowLayout.layoutInput.style.fontSize)
        assertEquals(nameLayout.size.height.toFloat(), bounds("name").height, .1f)
        assertEquals(windowLayout.size.height.toFloat(), bounds("subtitle").height, .1f)
        assertTrue("Icons yield width before shortening a fitting name", bounds("budget").width < 48f)
        touchEveryControl(f)
        compose.onNodeWithTag("title").performTouchInput { click(center) }

        compose.runOnIdle {
            f.assistantName = "这是一段超过手机标题可用空间的很长助手名字"
            f.windowName = "这是一段超过手机标题可用空间的很长窗口名称和备注"
        }
        assertSingleRow()
        assertTrue("Overlong assistant name ellipsizes", textLayout("name").isLineEllipsized(0))
        assertTrue("Overlong window name ellipsizes", textLayout("subtitle").isLineEllipsized(0))
        assertEquals(14.sp, textLayout("name").layoutInput.style.fontSize)
        assertEquals(10.sp, textLayout("subtitle").layoutInput.style.fontSize)
        touchEveryControl(f)
        compose.onNodeWithTag("title").performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(2, f.titleClicks) }
    }

    @Test fun wideScreensDistributeGapsInBothDirectionsWithoutGrowingControls() {
        val f = Fixture().apply { width = 720; unread = 235 }
        show(f)
        for (rtl in listOf(false, true)) {
            compose.runOnIdle { f.rtl = rtl }
            assertSingleRow()
            assertEvenGaps(rtl)
            assertEquals(44f, bounds("body").width, .1f)
            assertEquals(40f, bounds("web").width, .1f)
            assertEquals(48f, bounds("budget").width, .1f)
            touchEveryControl(f)
        }
    }

    @Test fun resizingAndRtlPreserveActionStateAndWideSingleRow() {
        val f = Fixture()
        show(f)
        compose.onNodeWithTag("body").performClick()
        assertEquals("1", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle { f.width = 720 }
        assertSingleRow()
        assertEquals("1", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle { f.width = 420; f.rtl = true }
        assertSingleRow()
        assertTrue("RTL starts with the title at the right", bounds("title").left >= bounds("body").right)
        assertTrue("RTL keeps navigation at the opposite end", bounds("drawer").right <= bounds("menu").left)
        assertEquals("1", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle { f.width = 320; f.rtl = true }
        assertSingleRow()
        assertTrue("Scaled RTL body remains left of the title", bounds("body").right <= bounds("title").left)
        assertTrue("Scaled RTL navigation remains at the left end", bounds("drawer").right <= bounds("menu").left)
        assertEquals("1", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        touchEveryControl(f)
        assertEquals("2", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle { f.scale = 2f }
        assertSingleRow()
        assertEquals("2", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        touchEveryControl(f)
        assertEquals("3", compose.onNodeWithTag("body").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun emptyLoadingEntryUsesNoSlotAndRemovingBodyKeepsWebState() {
        val f = Fixture().apply { width = 720; musicReady = false }
        show(f)
        compose.onNodeWithTag("music").assertDoesNotExist()
        compose.onNodeWithTag("web").performClick()
        assertEquals("1", compose.onNodeWithTag("web").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        assertTrue("Empty music entry leaves a single row", bounds("body").top < bounds("title").bottom)
        assertEvenGaps(rtl = false, tags = actionTags.filterNot { it == "music" })
        compose.runOnIdle { f.bodyVisible = false }
        compose.onNodeWithTag("body").assertDoesNotExist()
        assertEquals("1", compose.onNodeWithTag("web").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle { f.bodyVisible = true; f.musicReady = true; f.width = 320 }
        assertSingleRow()
        assertEquals("1", compose.onNodeWithTag("web").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }
}
