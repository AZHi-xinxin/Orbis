package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThemeVisualTransitionDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun transparentAndTranslucentDestinationsBlendPremultipliedColorsOverWallpaper() {
        val color = mutableStateOf(Color.Red)
        val epoch = mutableLongStateOf(0L)
        val fraction = mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalThemeVisualTransition provides ThemeVisualTransition(epoch.longValue, fraction)) {
                Box(Modifier.size(120.dp).background(Color.Green).testTag("alpha-frame")) {
                    Box(Modifier.matchParentSize().then(themeVisualTransitionModifier()).background(color.value))
                }
            }
        }
        fun pixel(): Color = compose.onNodeWithTag("alpha-frame").captureToImage().toPixelMap().let {
            it[it.width / 2, it.height / 2]
        }
        for (targetAlpha in listOf(0f, .2f, 1f)) {
            compose.runOnIdle { color.value = Color.Red; fraction.floatValue = 1f; epoch.longValue++ }
            assertEquals(1f, pixel().red, .03f)
            compose.runOnIdle { color.value = Color.Blue.copy(alpha = targetAlpha); fraction.floatValue = 0f; epoch.longValue++ }
            compose.waitForIdle()
            compose.onNodeWithTag("alpha-frame").captureToImage()
            compose.waitForIdle()
            for (amount in listOf(.25f, .5f, .75f, 1f)) {
                compose.runOnIdle { fraction.floatValue = amount }
                // old red*(1-t) + new blue*(alpha*t), then remaining alpha exposes green.
                val expected = Color(1f - amount, amount * (1f - targetAlpha), amount * targetAlpha)
                compose.waitUntil(5_000) {
                    val actual = pixel()
                    kotlin.math.abs(expected.red - actual.red) < .035f &&
                        kotlin.math.abs(expected.green - actual.green) < .035f &&
                        kotlin.math.abs(expected.blue - actual.blue) < .035f
                }
            }
        }
    }

    @Test fun onlyBackgroundBlendsAndThereIsOneInteractiveContentTree() {
        val color = mutableStateOf(Color.Red)
        val epoch = mutableLongStateOf(0L)
        val fraction = mutableFloatStateOf(1f)
        var enters = 0
        var exits = 0
        var clicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalThemeVisualTransition provides ThemeVisualTransition(epoch.longValue, fraction)) {
                Box(Modifier.size(160.dp).testTag("frame").clickable { clicks++ }) {
                    Box(Modifier.matchParentSize().then(themeVisualTransitionModifier()).background(color.value))
                    Text("单一内容", modifier = Modifier.testTag("content"))
                    Box(Modifier.size(12.dp).background(Color.Green).testTag("ink"))
                    DisposableEffect(Unit) { enters++; onDispose { exits++ } }
                }
            }
        }
        fun pixel(): Color = compose.onNodeWithTag("frame").captureToImage().toPixelMap().let {
            it[it.width / 2, it.height / 2]
        }
        assertEquals(1f, pixel().red, .03f)
        compose.runOnIdle { color.value = Color.Blue; fraction.floatValue = 0f; epoch.longValue++ }
        // Capturing the old draw layer is asynchronous; wait for a subsequent render before blending.
        compose.waitForIdle()
        compose.onNodeWithTag("frame").captureToImage()
        compose.waitForIdle()
        compose.runOnIdle { fraction.floatValue = .5f }
        compose.waitUntil(5_000) {
            val p = pixel()
            p.red in .45f..0.55f && p.blue in .45f..0.55f
        }
        val ink = compose.onNodeWithTag("ink", true).captureToImage().toPixelMap()
        assertEquals(1f, ink[ink.width / 2, ink.height / 2].green, .03f)
        compose.onAllNodesWithTag("content", true).assertCountEquals(1)
        compose.onNodeWithTag("frame").performClick()
        compose.runOnIdle { assertEquals(1, enters); assertEquals(0, exits); assertEquals(1, clicks); fraction.floatValue = 1f }
        assertEquals(1f, pixel().blue, .03f)
        assertEquals(0f, pixel().red, .03f)
    }

    @Test fun initialAndHiddenChangesSnapWhileVisibleChangesAnimate() {
        val key = mutableStateOf("base")
        val visible = mutableStateOf(true)
        lateinit var transition: ThemeVisualTransition
        compose.setContent { transition = rememberThemeVisualTransition(key.value, visible.value) }
        compose.runOnIdle { assertEquals(1f, transition.fraction.value, 0f) }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { key.value = "emotion" }
        compose.mainClock.advanceTimeBy(200)
        compose.runOnIdle { assertTrue(transition.fraction.value in 0.01f..0.8f) }
        compose.mainClock.advanceTimeBy(800)
        compose.runOnIdle { assertEquals(1f, transition.fraction.value, .001f); visible.value = false }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { key.value = "other" }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertEquals(1f, transition.fraction.value, 0f); visible.value = true }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertEquals(1f, transition.fraction.value, 0f) }
    }
}
