package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OrbisInterfaceActionsDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun cardOpacityAndHumanStrengthAffectOnlyTheActionBackground() {
        val paper = Color(0xFFE7D1A1)
        val wallpaper = Color(0xFF315F8B)
        val ink = Color(0xFFC32C31)
        val authored = ThemePackage(name = "操作条回归", interfaceTheme = ThemeInterface(
            surface = ThemeSurface(opacity = .2f), card = ThemeSurface(opacity = .85f)))
        val strength = mutableStateOf(1f)
        val themed = mutableStateOf(true)
        val enabled = mutableStateOf(true)
        var clicks = 0
        compose.setContent { MaterialTheme {
            OrbisVisualTheme(darkTheme = false, colors = OrbisPalette.Light.copy(panel = paper, ink = ink)) {
                val body = authored.withInterfaceBackgroundStrength(strength.value)
                CompositionLocalProvider(LocalInterfaceTheme provides
                    if (themed.value) ChatTheme(body, null) else null) {
                    Column(Modifier.width(240.dp).background(wallpaper)) {
                        OrbisInterfaceActionButton(onClick = { clicks++ }, enabled = enabled.value,
                            modifier = Modifier.fillMaxWidth().testTag("action")) {
                            Text("提醒")
                            Box(Modifier.size(12.dp).background(LocalContentColor.current).testTag("ink"))
                        }
                        Spacer(Modifier.height(12.dp))
                        OrbisInterfaceActionBar(Modifier.fillMaxWidth().testTag("action-bar")) {
                            TextButton(onClick = { clicks++ }, modifier = Modifier.fillMaxWidth()) {
                                Text("整理", color = ink)
                            }
                        }
                    }
                }
            }
        } }
        for (value in listOf(1f, .5f, 0f)) {
            compose.runOnIdle { strength.value = value }
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            val expected = paper.copy(alpha = .85f * value).compositeOver(wallpaper)
            for (tag in listOf("action", "action-bar")) {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                assertColorNear(expected, pixels[pixels.width / 4, pixels.height / 2])
            }
            val foreground = compose.onNodeWithTag("ink", useUnmergedTree = true).captureToImage().toPixelMap()
            assertColorNear(ink, foreground[foreground.width / 2, foreground.height / 2])
        }
        // Native ripple runs on RenderThread, outside Compose's virtual test clock.
        // Finish background/color measurements before any real pointer interaction.
        compose.runOnIdle { themed.value = false }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        for (tag in listOf("action", "action-bar")) {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            assertColorNear(wallpaper, pixels[pixels.width / 4, pixels.height / 2])
        }
        compose.runOnIdle { themed.value = true }
        for (value in listOf(1f, .5f, 0f)) {
            compose.runOnIdle { strength.value = value }
            compose.onNodeWithText("提醒").performClick()
            compose.onNodeWithText("整理").performClick()
        }
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("提醒").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(6, clicks); themed.value = false; enabled.value = true }
        compose.onNodeWithText("提醒").performClick()
        compose.runOnIdle { assertEquals(7, clicks) }
    }

    private fun assertColorNear(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, .025f)
        assertEquals(expected.green, actual.green, .025f)
        assertEquals(expected.blue, actual.blue, .025f)
    }
}
