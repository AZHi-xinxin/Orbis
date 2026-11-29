package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ExpressionSceneDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun FrontClipKeepsTheSameViewportTextPositionAsBack() {
        val front = mutableStateOf(false)
        val layer = ThemeSceneLayer(id = "position", text = "Same coordinates", x = 15f, y = 50f,
            fontSize = 22f, color = "#7B203D", opacity = 1f)
        compose.setContent {
            val plane = if (front.value) "front" else "back"
            CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(enabled = true,
                effects = ThemeExpression(scene = listOf(layer.copy(plane = plane)))), LocalThemePreviewTime provides 0L) {
                Box(Modifier.size(280.dp, 220.dp).background(Color.White).testTag("aligned-scene")) {
                    ThemeEmotionScene("viewport", plane, Modifier.matchParentSize().then(
                        if (front.value) Modifier.emotionViewportClip(PaddingValues(top = 20.dp, bottom = 45.dp)) else Modifier))
                }
            }
        }
        val back = compose.onNodeWithTag("aligned-scene").captureToImage().toPixelMap()
        compose.runOnIdle { front.value = true }
        val foreground = compose.onNodeWithTag("aligned-scene").captureToImage().toPixelMap()
        assertEquals(back.width, foreground.width); assertEquals(back.height, foreground.height)
        var painted = 0
        for (y in 0 until back.height) for (x in 0 until back.width) {
            assertEquals("the clipping boundary must not move authored text", back[x, y], foreground[x, y])
            if (back[x, y] != Color.White) painted++
        }
        assertTrue(painted > 100)
    }

    @Test fun NativeSceneMovesAndBlursWithoutAddingProseSemanticsOrCatchingTouches() {
        val time = mutableStateOf(0L)
        val enabled = mutableStateOf(true)
        var clicks = 0
        val effects = ThemeExpression(scene = listOf(
            ThemeSceneLayer(id = "behind", text = "decor-only", scope = "viewport", plane = "back",
                x = 2f, y = 2f, fontSize = 30f, color = "#FF0000", opacity = 1f, blur = 2f,
                motion = ThemeMotion(durationMs = 1000, alternate = false,
                    frames = listOf(ThemeKeyframe(0f), ThemeKeyframe(1f, y = 45f)))),
            ThemeSceneLayer(id = "front", noise = ThemeNoiseText("🐈01", 25, 4, 240),
                scope = "viewport", plane = "front", x = 0f, y = 30f,
                width = 100f, fontSize = 55f, color = "#CC2244", opacity = .4f)))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(enabled.value, effects = effects),
                LocalThemePreviewTime provides time.value) {
                Box(Modifier.size(280.dp, 220.dp).background(Color.White).testTag("scene")) {
                    ThemeEmotionScene("viewport", "back", Modifier.matchParentSize())
                    Button(onClick = { clicks++ }, Modifier.align(Alignment.Center).testTag("real-action")) { Text("实际正文") }
                    ThemeEmotionScene("viewport", "front", Modifier.matchParentSize())
                }
            }
        } }
        val first = compose.onNodeWithTag("scene").captureToImage().toPixelMap()
        compose.onNodeWithText("decor-only", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("real-action").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks); time.value = 500 }
        val moved = compose.onNodeWithTag("scene").captureToImage().toPixelMap()
        var changed = 0
        for (y in 0 until first.height) for (x in 0 until first.width) if (first[x, y] != moved[x, y]) changed++
        assertTrue("scene time must change actual painted pixels", changed > 100)
        compose.runOnIdle { enabled.value = false }
        val off = compose.onNodeWithTag("scene").captureToImage().toPixelMap()
        assertEquals(Color.White, off[5, 5])
        compose.onNodeWithText("实际正文").assertExists()
        compose.onNodeWithTag("real-action").performTouchInput { click() }
        compose.runOnIdle { assertEquals(2, clicks) }
    }

    @Test fun RealMessageProviderGatesLatestVisibleAndForegroundAndSharesOneTimeAcrossItsParts() {
        val time = mutableLongStateOf(0L)
        val active = mutableStateOf(true)
        val oldVisible = mutableStateOf(true)
        val effects = mutableStateOf(ThemeExpression(playback = ThemeExpressionPlayback(restartOnEnter = true)))
        val sampled = mutableMapOf<String, Long>()
        compose.setContent {
            val registry = remember { ExpressionPlayheads() }
            CompositionLocalProvider(LocalThemeMotionClock provides time, LocalThemeMotionActive provides active.value,
                LocalExpressionPlayheads provides registry,
                LocalEmotionDisplay provides EmotionDisplay(enabled = true, effects = effects.value)) {
                Column {
                    for ((id, latest) in listOf("old" to false, "latest" to true)) {
                        EmotionMessagePlayback(id, true, latest, if (latest) true else oldVisible.value) {
                            val first = expressionElapsedMillis(effects.value, LocalEmotionAnimate.current)
                            val second = expressionElapsedMillis(effects.value, LocalEmotionAnimate.current)
                            SideEffect { sampled[id] = first; sampled["$id-second"] = second }
                            Text(id)
                        }
                    }
                }
            }
        }
        compose.runOnIdle { time.longValue = 500 }
        compose.runOnIdle { assertEquals(0L, sampled["old"]); assertEquals(500L, sampled["latest"])
            assertEquals(sampled["latest"], sampled["latest-second"])
            effects.value = effects.value.copy(playback = effects.value.playback.copy(target = "visible")) }
        compose.runOnIdle { time.longValue = 1000 }
        compose.runOnIdle { assertEquals(500L, sampled["old"]); oldVisible.value = false }
        compose.runOnIdle { time.longValue = 1200 }
        compose.runOnIdle { assertEquals(0L, sampled["old"]); oldVisible.value = true }
        compose.runOnIdle { assertEquals(0L, sampled["old"]); time.longValue = 1500 }
        compose.runOnIdle { assertEquals(300L, sampled["old"]); active.value = false }
        compose.runOnIdle { assertEquals(0L, sampled["old"]); assertEquals(0L, sampled["latest"]); active.value = true }
        compose.runOnIdle { assertEquals(0L, sampled["old"]); assertEquals(0L, sampled["latest"]); time.longValue = 1800 }
        compose.runOnIdle { assertEquals(300L, sampled["old"]); assertEquals(300L, sampled["latest"]) }
    }
}
