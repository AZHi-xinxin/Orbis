package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class ThemeLauncherSectionsDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun originalSectionsKeepTheirEntriesAndCompactControlsAreAtTheBottomWithReadableColors() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"launcher-sections-${UUID.randomUUID()}").canonicalFile
        val store=ThemeRepository(root.resolve("orbis-themes/owner"))
        val saved=store.saveLauncher(ThemeLauncherLayout(hidden=setOf("BODY")),0)
        val colors=OrbisPalette.Dark.copy(page=Color(0xFF30231D),panel=Color(0xFF403025),
            raisedPanel=Color(0xFF453326),ink=Color(0xFFF5E8D3),mutedInk=Color(0xFFD4BFA4),border=Color(0xFF80644C))
        try {
            compose.setContent {MaterialTheme {OrbisVisualTheme(darkTheme=true,colors=colors) {
                OrbisLauncherGrid(store,Modifier.width(360.dp).height(650.dp).background(colors.page),
                    header={Text("工具与娱乐",color=colors.ink)},footer={Text("设备权限在后台管理",color=colors.mutedInk)}) {id,_,modifier ->
                    val item=orbisToolEntries.firstOrNull {it.destination.name==id}
                    if(item!=null) ToolsTile(item,true,modifier) {}
                    else if(id=="ENCOUNTER") OrbisEncounterBannerCard(themeLauncherCatalog.getValue(id),"合成说明","进入原野 ›",{},modifier)
                    else if(id in setOf("TABLETOP","BOARDGAMES")) OrbisToolEntryCard(themeLauncherCatalog.getValue(id),"合成说明",{},modifier) {Text("✦")}
                    else OutlinedButton(onClick={},modifier=modifier) {Text(themeLauncherCatalog.getValue(id))}
                }
            }}}
            compose.onNodeWithText("工作台").assertExists()
            compose.onNodeWithText("我的工具").assertDoesNotExist()
            compose.onNodeWithTag("tool-layout-controls").assertDoesNotExist()
            val community=compose.onNodeWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNode().boundsInRoot
            val reminder=compose.onNodeWithTag("tool-shortcut-TOPIC_REMINDER").fetchSemanticsNode().boundsInRoot
            capture("axu-launcher328-top.png")
            assertTrue("Reminder must follow the community row: $community / $reminder",reminder.top>=community.bottom)
            val gridBounds=compose.onNodeWithTag("orbis-tool-grid").fetchSemanticsNode().boundsInRoot
            assertEquals("Full-width strip must span every column, including large-font layouts",
                gridBounds.width-28*context.resources.displayMetrics.density,reminder.width,2f)
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasText("休息一下"))
            compose.onNodeWithText("休息一下").assertIsDisplayed()
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasTestTag("tool-layout-controls"))
            compose.onNodeWithText("整理布局").assertIsDisplayed();compose.onNodeWithText("已隐藏 1").assertIsDisplayed()
            val control=compose.onNodeWithTag("tool-layout-controls").fetchSemanticsNode().boundsInRoot
            assertTrue(control.height<=56*context.resources.displayMetrics.density)
            val layouts=mutableListOf<TextLayoutResult>()
            compose.onNodeWithText("整理布局").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {it(layouts)}
            assertEquals(colors.ink,layouts.single().layoutInput.style.color)
            capture("axu-launcher328-bottom.png")
            compose.onNodeWithText("已隐藏 1").performClick()
            compose.onNodeWithTag("restore-shortcut-BODY").assertIsDisplayed()
            assertEquals(saved,store.snapshot().launcher)
        } finally {root.deleteRecursively()}
    }
    private fun capture(name:String) {
        val b=compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,name).outputStream().use {
            b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
        }
    }
}
