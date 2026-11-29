package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import me.rerere.rikkahub.data.ai.tools.orbisToolGroupsForLauncher
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionAllowed
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@RunWith(AndroidJUnit4::class)
class OrbisToolCatalogDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    private fun capture(tag: String, name: String) {
        val bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "tool-catalog343-$name.png")
            .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun groupSwitchAtLargeFontShowsStoppedAndCanRestoreWithoutChangingOtherGroups() {
        val stopped = mutableStateOf(setOf("community", "body"))
        val actions = mutableListOf<Pair<String, Boolean>>()
        compose.setContent {
            val density = LocalDensity.current
            MaterialTheme { CompositionLocalProvider(LocalDensity provides Density(density.density, 1.8f)) {
                OrbisToolCatalogDialog("合成助手", stopped.value, false, null,
                    onChange = { id, stop ->
                        actions += id to stop
                        stopped.value = if (stop) stopped.value + id else stopped.value - id
                    }, onDismiss = {})
            } }
        }
        compose.onNodeWithTag("ai-tool-catalog-list").performScrollToNode(hasTestTag("tool-catalog-group-community"))
        compose.onNodeWithTag("tool-catalog-group-community").assertIsOff().performClick()
        compose.onNodeWithTag("tool-catalog-group-community").assertIsOn()
        capture("ai-tool-catalog", "directory-1_8")
        compose.runOnIdle {
            assertEquals(listOf("community" to false), actions)
            assertEquals(setOf("body"), stopped.value)
        }
        compose.onNodeWithTag("ai-tool-catalog-list").performScrollToNode(hasTestTag("tool-catalog-group-call_records"))
        compose.onNodeWithTag("tool-catalog-group-call_records").assertIsDisplayed()
    }

    @Test fun linkedHideDialogScrollsAndKeepsBothChoicesWithAiMaterial() {
        var hideOnly = 0; var hideAndStop = 0
        val body = ThemePackage(name = "合成目录", interfaceTheme = ThemeInterface(
            colors = ThemeColors(text = "#112233", surface = "#EEDDCC")))
        compose.setContent {
            val density = LocalDensity.current
            MaterialTheme { CompositionLocalProvider(LocalDensity provides Density(density.density, 1.8f),
                LocalChatTheme provides ChatTheme(body, null)) { OrbisInterfaceTheme {
                OrbisLauncherHideDialog("SECRET_BASE", "合成助手", orbisToolGroupsForLauncher("SECRET_BASE"),
                    false, null, { hideOnly++ }, { hideAndStop++ }, {}, {})
            } } }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("hide-shortcut-title").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(Color(0xFF112233), layouts.single().layoutInput.style.color)
        compose.onNodeWithText("联动入口：", substring = true).assertExists()
        capture("hide-shortcut-options", "hide-details-1_8")
        compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-only"))
        compose.onNodeWithTag("hide-shortcut-only").assertIsDisplayed().performClick()
        compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-and-stop"))
        compose.onNodeWithTag("hide-shortcut-and-stop").assertIsDisplayed()
        capture("hide-shortcut-options", "hide-actions-1_8")
        compose.onNodeWithTag("hide-shortcut-and-stop").performClick()
        compose.runOnIdle { assertEquals(1, hideOnly); assertEquals(1, hideAndStop) }
    }

    @Test fun launcherStopThenHideAndAiRestoreKeepGroupStopAndOtherOwner() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "tool-catalog-${UUID.randomUUID()}").canonicalFile
        try {
            val store = ThemeRepository(root.resolve("orbis-themes/owner"))
            val other = ThemeRepository(root.resolve("orbis-themes/other"))
            var stopped = emptySet<String>()
            compose.setContent { MaterialTheme {
                CompositionLocalProvider(LocalThemeMotionAllowed provides false) {
                    OrbisLauncherGrid(store, Modifier.width(320.dp).height(620.dp).background(Color.White),
                        header = {}, footer = {}, assistantName = "合成助手",
                        toolGroupsForEntry = ::orbisToolGroupsForLauncher,
                        onStopToolGroups = { ids -> stopped = stopped + ids; true }, onOpenToolCatalog = {}) { id, _, modifier ->
                        OrbisToolEntryCard(id, "合成入口", {}, modifier) { Text("✦") }
                    }
                }
            } }
            compose.waitUntil(5000) { compose.onAllNodesWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasTestTag("tool-layout-controls"))
            compose.onNodeWithText("整理布局").performClick()
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasTestTag("tool-shortcut-COMMUNITY"))
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").performClick()
            compose.onNodeWithTag("hide-shortcut-options").assertExists()
            compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-only"))
            compose.onNodeWithTag("hide-shortcut-only").performClick()
            compose.waitUntil(5000) { "COMMUNITY" in store.snapshot().launcher.hidden }
            assertTrue(stopped.isEmpty())
            store.restoreLauncher(setOf("COMMUNITY"))
            compose.waitUntil(5000) { compose.onAllNodesWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").performClick()
            compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-and-stop"))
            compose.onNodeWithTag("hide-shortcut-and-stop").performClick()
            compose.waitUntil(5000) { "COMMUNITY" in store.snapshot().launcher.hidden }
            assertEquals(setOf("community"), stopped)
            store.restoreLauncher(setOf("COMMUNITY"))
            compose.waitUntil(5000) { compose.onAllNodesWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(setOf("community"), stopped)
            assertEquals(ThemeLauncherLayout(), other.snapshot().launcher)
        } finally { root.deleteRecursively() }
    }
    @Test fun layoutConflictReportsSavedStopAndKeepsConcurrentLayout() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "tool-catalog-conflict-${UUID.randomUUID()}").canonicalFile
        try {
            val store = ThemeRepository(root.resolve("orbis-themes/owner"))
            var stopped = emptySet<String>()
            compose.setContent { MaterialTheme {
                CompositionLocalProvider(LocalThemeMotionAllowed provides false) {
                    OrbisLauncherGrid(store, Modifier.width(320.dp).height(620.dp), header = {}, footer = {},
                        assistantName = "合成助手", toolGroupsForEntry = ::orbisToolGroupsForLauncher,
                        onStopToolGroups = { ids ->
                            stopped = stopped + ids
                            val concurrent = store.snapshot().launcher
                            store.saveLauncher(concurrent.copy(hidden = concurrent.hidden + "ATTACHMENTS"), concurrent.revision)
                            true
                        }, onOpenToolCatalog = {}) { id, _, modifier ->
                        OrbisToolEntryCard(id, "合成入口", {}, modifier) { Text("✦") }
                    }
                }
            } }
            compose.waitUntil(5000) { compose.onAllNodesWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasTestTag("tool-layout-controls"))
            compose.onNodeWithText("整理布局").performClick()
            compose.onNodeWithTag("orbis-tool-grid").performScrollToNode(hasTestTag("tool-shortcut-COMMUNITY"))
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").performClick()
            compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-and-stop"))
            compose.onNodeWithTag("hide-shortcut-and-stop").performClick()
            compose.waitUntil(5000) {
                stopped.isNotEmpty() && compose.onAllNodesWithTag("hide-shortcut-and-stop").fetchSemanticsNodes()
                    .singleOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
            }
            compose.onNodeWithTag("hide-shortcut-options-list").performScrollToNode(hasTestTag("hide-shortcut-error"))
            compose.onNodeWithTag("hide-shortcut-error").assertTextContains("已停止供给", substring = true)
                .assertTextContains("入口隐藏未保存", substring = true)
            assertEquals(setOf("community"), stopped)
            assertEquals(setOf("ATTACHMENTS"), store.snapshot().launcher.hidden)
        } finally { root.deleteRecursively() }
    }

}
