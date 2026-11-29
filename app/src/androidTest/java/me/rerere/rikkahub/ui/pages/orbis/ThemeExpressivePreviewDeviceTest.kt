package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.LocalThemePreviewTime
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ThemeExpressivePreviewDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun fixedTimePreviewShowsActualTextVariationAndNamedStylesWithoutChangingProse() {
        val time = mutableLongStateOf(0)
        val body = ThemePackage(name = "合成文字预览", expression = ThemeExpression(
            textStyle = ThemeExpressiveTextStyle(opacity = .8f),
            textStyles = linkedMapOf("focus" to ThemeExpressiveTextStyle(scale = 1.4f, color = "#B52A50", shake = .25f),
                "quiet" to ThemeExpressiveTextStyle(scale = .7f, opacity = .5f)),
            textVariation = ThemeTextVariation(minScale = .8f, maxScale = 1.3f, seed = 17, refreshMs = 250),
        ))
        val raw = themePreviewAssistantText(body)
        val authored = themeJson.encodeToString(body)
        compose.setContent { MaterialTheme { OrbisVisualTheme {
            CompositionLocalProvider(LocalSettings provides Settings(), LocalThemePreviewTime provides time.longValue) {
                Box(Modifier.width(340.dp)) { ThemeChatPreview(body, compact = true, animate = false) }
            }
        } } }
        compose.onNodeWithTag("theme-preview-assistant-text").assertTextContains("风经过窗边，别急，看这里。", substring = true)
        val before = semanticText(compose.onNodeWithTag("theme-preview-assistant-text").fetchSemanticsNode())
        assertFalse(before.contains("[fx=")); assertTrue(before.contains("样式 1")); assertTrue(before.contains("样式 2"))
        val a = capture("theme-preview-assistant-text")
        compose.runOnIdle { time.longValue = 1000 }
        val b = capture("theme-preview-assistant-text")
        try {
            assertFalse("Actual text pixels must change at the fixed preview time", a.sameAs(b))
            assertEquals(before, semanticText(compose.onNodeWithTag("theme-preview-assistant-text").fetchSemanticsNode()))
            assertEquals(raw, themePreviewAssistantText(body)); assertEquals(authored, themeJson.encodeToString(body))
            save(a, "text-0"); save(b, "text-1000")
        } finally { a.recycle(); b.recycle() }
    }

    @Test fun sceneNoiseChangesPixelsButIsAbsentFromParagraphAndAccessibilityText() {
        val time = mutableLongStateOf(0)
        val body = ThemePackage(name = "合成装饰预览", expression = ThemeExpression(scene = listOf(
            ThemeSceneLayer(id = "paint_only", text = "SCENE_GLYPHS", plane = "front", x = 10f, y = 8f,
                width = 80f, fontSize = 28f, color = "#C43B57", opacity = .6f),
            ThemeSceneLayer(id = "noise_only", noise = ThemeNoiseText(alphabet = "▓░§", length = 48, seed = 27, refreshMs = 250),
                plane = "front", x = 10f, y = 55f, width = 80f, fontSize = 26f, color = "#C43B57", opacity = .7f),
        )))
        val raw = themePreviewAssistantText(body)
        val authored = themeJson.encodeToString(body)
        compose.setContent { MaterialTheme { OrbisVisualTheme {
            CompositionLocalProvider(LocalSettings provides Settings(), LocalThemePreviewTime provides time.longValue) {
                Box(Modifier.width(340.dp).testTag("scene-preview")) { ThemeChatPreview(body, compact = true, animate = false) }
            }
        } } }
        val before = semanticText(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        assertTrue(before.contains(raw))
        listOf("SCENE_GLYPHS", "▓", "░", "§").forEach { assertFalse(before.contains(it)) }
        val a = capture("scene-preview")
        compose.runOnIdle { time.longValue = 1000 }
        val b = capture("scene-preview")
        try {
            assertFalse("Host scene glyphs must change visible pixels", a.sameAs(b))
            assertEquals(before, semanticText(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()))
            assertEquals(raw, themePreviewAssistantText(body)); assertEquals(authored, themeJson.encodeToString(body))
            save(a, "scene-0"); save(b, "scene-1000")
        } finally { a.recycle(); b.recycle() }
    }

    private fun capture(tag: String): Bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        .copy(Bitmap.Config.ARGB_8888, false)
    private fun semanticText(node: SemanticsNode): String = buildString {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { append(it.text) }
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { append(it) }
        node.children.forEach { append(semanticText(it)) }
    }
    private fun save(bitmap: Bitmap, suffix: String) {
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "axu-expressive-preview-$suffix.png")
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
