package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.OrbisAtlasDisplayMode
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.theme.ThemeColors
import me.rerere.rikkahub.data.orbis.theme.ThemeInterface
import me.rerere.rikkahub.data.orbis.theme.ThemePackage
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Real native stars, glow, controls and metadata must match the original unthemed rendering. */
class OrbisAtlasAppearanceDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun aiThemeChangesNavigationOnlyInBothAtlasModes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val themed = mutableStateOf(false)
        val mode = mutableStateOf(OrbisAtlasDisplayMode.LIGHTWEIGHT)
        val graph = Atlas.demo()
        val paper = ChatTheme(ThemePackage(name = "合成浅纸",
            colors = ThemeColors(background = "#E8DFCD", surface = "#F1E4D0",
                primary = "#795C3B", text = "#493B2D"), interfaceTheme = ThemeInterface()), image = null)
        var controlClicks = 0
        compose.setContent {
            OrbisVisualTheme(darkTheme = true, colors = OrbisPalette.Dark) {
                CompositionLocalProvider(LocalChatTheme provides if (themed.value) paper else null) {
                    OrbisInterfaceTheme {
                        Column(Modifier.fillMaxSize()) {
                            OrbisPageHeader("记忆星盘", subtitle = "导航跟随当前主题",
                                navigationIcon = {}, modifier = Modifier.clipToBounds().testTag("atlas-header"))
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                val content: @Composable () -> Unit = {
                                    Box(Modifier.fillMaxSize().background(Color(0xFF080A17)).testTag("atlas-body")) {
                                        OrbisMemoryAtlasCanvas(graph, { Atlas.Camera() }, { 18.0 }, selected = 0,
                                            motionLabel = "静止合成示例", motionAllowed = false, onCamera = {},
                                            onSelected = {}, onDragging = {}, onReset = {}, onToggleMotion = {},
                                            modifier = Modifier.fillMaxSize(), displayMode = mode.value)
                                        OrbisDesireGlow(11, false, Modifier.fillMaxSize(), showLabel = false)
                                        Row(Modifier.align(Alignment.TopEnd), verticalAlignment = Alignment.CenterVertically) {
                                            Text("记忆星盘", color = atlasInk())
                                            AtlasControl("+", "测试放大星盘", onClick = { controlClicks++ })
                                        }
                                        AtlasMetadata(graph.stars.first(), true, {},
                                            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp))
                                    }
                                }
                                // The reference is the existing render path without any AI interface theme.
                                if (themed.value) OrbisAtlasContentTheme(content) else content()
                            }
                            // Compare each region independently; navigation shadows must not enter the atlas crop.
                            OrbisBottomDock("当前 星盘", {}, {}, modifier = Modifier.clipToBounds().testTag("atlas-dock"),
                                windowInsets = WindowInsets(0, 0, 0, 0))
                        }
                    }
                }
            }
        }
        for (display in OrbisAtlasDisplayMode.entries) {
            compose.runOnIdle { mode.value = display; themed.value = false }
            compose.waitForIdle()
            val original = compose.onNodeWithTag("atlas-body").captureToImage().asAndroidBitmap()
            val originalHeader = compose.onNodeWithTag("atlas-header").captureToImage().asAndroidBitmap()
            val originalDock = compose.onNodeWithTag("atlas-dock").captureToImage().asAndroidBitmap()
            compose.runOnIdle { themed.value = true }
            compose.waitForIdle()
            val actual = compose.onNodeWithTag("atlas-body").captureToImage().asAndroidBitmap()
            assertTrue("$display interior must keep its original pixels", original.sameAs(actual))
            assertFalse("Header must retain the AI theme",
                originalHeader.sameAs(compose.onNodeWithTag("atlas-header").captureToImage().asAndroidBitmap()))
            assertFalse("Dock must retain the AI theme",
                originalDock.sameAs(compose.onNodeWithTag("atlas-dock").captureToImage().asAndroidBitmap()))
            File(context.cacheDir, "atlas-original-${display.storedValue}.png").outputStream().use {
                original.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            File(context.cacheDir, "atlas-themed-${display.storedValue}.png").outputStream().use {
                actual.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.onNodeWithContentDescription("测试放大星盘").performClick()
        }
        compose.runOnIdle { assertEquals(OrbisAtlasDisplayMode.entries.size, controlClicks) }
    }
}
