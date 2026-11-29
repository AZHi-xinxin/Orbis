package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.boundary.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.LocalThemeImageReadiness
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionAllowed
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt

/** Synthetic owners only. Real host/quota/draft callbacks remain under the themed native surface. */
class BoundaryThemeDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private data class Fixture(val owner: String, val store: SettingsStore, val host: BoundaryHost)
    private fun fixture(): Fixture {
        check(context.packageName.endsWith(".bodylab"))
        val model = Model(modelId = "synthetic-pause-theme")
        val assistant = Assistant(chatModelId = model.id)
        val store = SettingsStore(context, AppScope().also { it.cancel() }).also {
            it.settingsFlow.value = Settings(assistants = listOf(assistant),
                providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
        }
        val host = BoundaryHost.get(context)
        val owner = assistant.id.toString()
        host.grant(owner, BOUNDARY_CATEGORIES)
        host.update(owner) { changeBoundary(it, it.revision, "chat", "pause", "conversation", "",
            reason = "合成暂停说明", allowRequest = true, until = System.currentTimeMillis() + 120_000,
            now = System.currentTimeMillis()) }
        return Fixture(owner, store, host)
    }
    private fun titleColor(): Color {
        return textLayout(compose.onNodeWithTag("boundary-pause-title")).layoutInput.style.color
    }
    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
    private fun screenshot(tag: String, name: String) {
        compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap().let { image ->
            File(context.getExternalFilesDir(null), name).outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
    private fun paperPixel(): Color {
        val pixels = compose.onNodeWithTag("boundary-pause").captureToImage().toPixelMap()
        return pixels[pixels.width * 3 / 4, pixels.height - 8]
    }
    private fun near(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, .025f)
        assertEquals(expected.green, actual.green, .025f)
        assertEquals(expected.blue, actual.blue, .025f)
    }
    private fun crossPalette() = ThemePackage(name = "交叉浅深色合成",
        chrome = ThemeChrome(composer = "#FFFFFF", onComposer = "#111111"),
        interfaceTheme = ThemeInterface(colors = ThemeColors(background = "#111111", surface = "#111111",
            text = "#FFFFFF", textSecondary = "#DDDDDD", primary = "#FFFFFF", onPrimary = "#111111")))

    @Test fun pauseAndDialogFollowAiFontOrHumanPreferenceWithoutScalingTwice() {
        val f = fixture()
        f.host.update(f.owner) { old -> old.copy(conversations = old.conversations.mapValues { (_, pause) ->
            pause.copy(reason = "iiiiWWWW")
        }) }
        f.store.settingsFlow.value = f.store.settingsFlow.value.let { old -> old.copy(
            displaySetting = old.displaySetting.copy(chatFontFamily = ChatFontFamily.SERIF, fontSizeRatio = .95f)) }
        val shown = mutableStateOf(ChatTheme(crossPalette().copy(
            typography = ThemeTypography(fontFamily = "monospace", fontSizeScale = 1.15f)), null,
            followHumanFont = false))
        var inherited: Typography? = null
        compose.setContent { MaterialTheme {
            val baseTypography = MaterialTheme.typography
            SideEffect { inherited = baseTypography }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.25f),
                LocalChatTheme provides shown.value) {
                Box(Modifier.width(320.dp).background(Color(0xFF315F8B))) {
                    BoundaryInput(f.owner, "chat", { _, _ -> error("not submitted") }, f.store) { Text("原输入框") }
                }
            }
        } }
        fun assertFont(family: FontFamily, humanRatio: Float) {
            val title = textLayout(compose.onNodeWithTag("boundary-pause-title"))
            val prose = textLayout(compose.onNodeWithText("iiiiWWWW"))
            assertEquals(family, title.layoutInput.style.fontFamily)
            assertEquals(family, prose.layoutInput.style.fontFamily)
            assertEquals(inherited!!.titleSmall.fontSize.value * humanRatio * 1.15f,
                title.layoutInput.style.fontSize.value, .001f)
            assertEquals(inherited!!.bodySmall.fontSize.value * humanRatio * 1.15f,
                prose.layoutInput.style.fontSize.value, .001f)
            assertEquals(inherited!!.titleSmall.fontWeight, title.layoutInput.style.fontWeight)
            assertEquals(inherited!!.bodySmall.lineHeight.value * humanRatio * 1.15f,
                prose.layoutInput.style.lineHeight.value, .001f)
            assertEquals(1.25f, title.layoutInput.density.fontScale, 0f)
            assertTrue("Native title hierarchy survives", title.layoutInput.style.fontSize.value > prose.layoutInput.style.fontSize.value)
        }
        assertFont(FontFamily.Monospace, .95f)
        val mono = textLayout(compose.onNodeWithText("iiiiWWWW"))
        assertEquals("Native mono glyph advances", mono.getBoundingBox(0).width, mono.getBoundingBox(4).width, 1f)
        screenshot("boundary-pause", "boundary-theme-ai-font.png")
        compose.runOnIdle { shown.value = shown.value.copy(body = shown.value.body.copy(
            typography = shown.value.body.typography.copy(fontFamily = "serif"))) }
        assertFont(FontFamily.Serif, .95f)
        val serif = textLayout(compose.onNodeWithText("iiiiWWWW"))
        assertTrue("Native glyphs use the changed family", serif.getBoundingBox(4).width > serif.getBoundingBox(0).width * 1.5f)
        compose.runOnIdle {
            shown.value = shown.value.copy(followHumanFont = true)
            f.store.settingsFlow.value = f.store.settingsFlow.value.let { old -> old.copy(
                displaySetting = old.displaySetting.copy(chatFontFamily = ChatFontFamily.MONOSPACE, fontSizeRatio = 1.1f)) }
        }
        assertFont(FontFamily.Monospace, 1.1f)
        compose.onNodeWithText("申请继续").performClick()
        compose.onNodeWithTag("boundary-request-text").performScrollTo().performTextInput("合成字体检查")
        fun assertDialogFont(family: FontFamily) {
            val title = textLayout(compose.onNode(hasText("申请继续") and hasAnyAncestor(hasTestTag("boundary-request-dialog"))))
            val field = textLayout(compose.onNodeWithTag("boundary-request-text"))
            assertEquals(family, title.layoutInput.style.fontFamily)
            assertEquals(family, field.layoutInput.style.fontFamily)
            assertEquals(inherited!!.headlineSmall.fontSize.value * 1.1f * 1.15f,
                title.layoutInput.style.fontSize.value, .001f)
            assertEquals(inherited!!.bodyLarge.fontSize.value * 1.1f * 1.15f,
                field.layoutInput.style.fontSize.value, .001f)
        }
        assertDialogFont(FontFamily.Monospace)
        compose.runOnIdle { f.store.settingsFlow.value = f.store.settingsFlow.value.let { old -> old.copy(
            displaySetting = old.displaySetting.copy(chatFontFamily = ChatFontFamily.SERIF)) } }
        assertDialogFont(FontFamily.Serif)
        screenshot("boundary-request-dialog", "boundary-theme-human-font-dialog.png")
        compose.onNodeWithText("返回").performScrollTo().assertIsDisplayed().performClick()
        assertFont(FontFamily.Serif, 1.1f)
        assertEquals(3, f.host.pause(f.owner, "chat")!!.requestsRemaining)
    }

    @Test fun chatOnlyAndOppositeInterfacePalettesKeepPairedReadableInkAndPaper() {
        val f = fixture()
        val body = mutableStateOf(ThemePackage(name = "仅聊天", chrome = ThemeChrome(
            composer = "#E7D1A1", onComposer = "#392A1F")))
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body.value, null)) {
                Box(Modifier.width(320.dp).background(Color(0xFF315F8B))) {
                    BoundaryInput(f.owner, "chat", { _, _ -> error("not submitted") }, f.store) { Text("原输入框") }
                }
            }
        } }
        assertEquals(Color(0xFF392A1F), titleColor())
        near(Color(0xFFE7D1A1), paperPixel())
        screenshot("boundary-pause", "boundary-theme-chat-only.png")
        compose.runOnIdle { body.value = crossPalette().also { it.validate() } }
        compose.waitForIdle()
        assertEquals(Color(0xFF111111), titleColor())
        near(Color.White, paperPixel())
        screenshot("boundary-pause", "boundary-theme-cross-palette.png")
        compose.runOnIdle { body.value = body.value.copy(chrome = ThemeChrome()) }
        compose.waitForIdle()
        assertEquals(Color.White, titleColor())
        near(Color(0xFF111111), paperPixel())
        compose.onNodeWithText("剩余申请次数 3/3").assertIsDisplayed()
    }

    @Test fun cardStrengthChangesOnlyMaterialAndHumanChromeInkStaysOpaque() {
        val f = fixture()
        val wallpaper = Color(0xFF315F8B)
        val paper = Color(0xFFE7D1A1)
        val ink = Color(0xFF8D173F)
        val authored = ThemePackage(name = "合成透明卡片",
            chrome = ThemeChrome(composer = "#E7D1A1", onComposer = "#392A1F"),
            interfaceTheme = ThemeInterface(card = ThemeSurface(opacity = .85f)))
        val strength = mutableStateOf(1f)
        compose.setContent { MaterialTheme {
            val shown = MaterialTextColors(chrome = "#8D173F").display(authored)
                .withInterfaceBackgroundStrength(strength.value)
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(shown, null)) {
                Box(Modifier.width(320.dp).background(wallpaper)) {
                    BoundaryInput(f.owner, "chat", { _, _ -> "not submitted" }, f.store) { Text("原输入框") }
                }
            }
        } }
        for (value in listOf(1f, .5f, 0f)) {
            compose.runOnIdle { strength.value = value }
            compose.waitForIdle()
            near(paper.copy(alpha = .85f * value).compositeOver(wallpaper), paperPixel())
            assertEquals(ink, titleColor())
            assertEquals(1f, titleColor().alpha, 0f)
            assertEquals(3, f.host.pause(f.owner, "chat")!!.requestsRemaining)
        }
        // Pixels are measured before starting native ripples.
        compose.onNodeWithText("申请继续").performClick()
        compose.onNodeWithText("提交申请").assertIsNotEnabled()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithText("剩余申请次数 3/3").assertIsDisplayed()
    }

    @Test fun transparentImageFrameHasNoOutlinedRectangleBehindItsEdges() {
        val f = fixture()
        val wallpaper = Color(0xFF315F8B)
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        for (y in 8 until 56) for (x in 8 until 56) bitmap.setPixel(x, y, 0xFFE3BE80.toInt())
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val name = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } + ".png"
        val file = File(context.cacheDir, "boundary-$name").also { it.writeBytes(bytes) }
        val ready = mutableStateMapOf<Any, State<Boolean>>()
        val body = ThemePackage(name = "透明纸边", assets = listOf(name),
            interfaceTheme = ThemeInterface(card = ThemeSurface(imageFrame = ThemeImageFrame(name, mode = "stretch"))))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body, null, assets = mapOf(name to file.absolutePath)),
                LocalThemeImageReadiness provides ready, LocalThemeMotionAllowed provides false) {
                Box(Modifier.width(320.dp).background(wallpaper)) {
                    BoundaryInput(f.owner, "chat", { _, _ -> "not submitted" }, f.store) { Text("原输入框") }
                }
            }
        } }
        compose.waitUntil(5000) { ready.isNotEmpty() && ready.values.all { it.value } }
        val pixels = compose.onNodeWithTag("boundary-pause").captureToImage().toPixelMap()
        near(wallpaper, pixels[pixels.width / 2, 4])
        var paperPixels = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val c = pixels[x, y]
            if (c.red > .8f && c.green > .6f && c.blue < .6f) paperPixels++
        }
        assertTrue("Actual supplied image painted", paperPixels > 500)
        screenshot("boundary-pause", "boundary-theme-frame.png")
        assertEquals(3, f.host.pause(f.owner, "chat")!!.requestsRemaining)
    }

    @Test fun largeTextDialogKeepsInputButtonsDraftAndExpiryBehavior() {
        val f = fixture()
        var submitted = 0
        var actualDensity = 1f
        compose.setContent { MaterialTheme {
            val density = LocalDensity.current
            SideEffect { actualDensity = density.density }
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.6f),
                LocalChatTheme provides ChatTheme(crossPalette(), null)) {
                Box(Modifier.width(300.dp).background(Color(0xFF315F8B))) {
                    BoundaryInput(f.owner, "chat", { _, _ ->
                        submitted++
                        error("续聊仍有生成、工具或保存任务，请结束后再整理历史。")
                    }, f.store) { Text("恢复的原输入框") }
                }
            }
        } }
        compose.onNodeWithText("申请继续").performClick()
        compose.onNodeWithText("提交申请").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("boundary-request-text").performScrollTo().performTextInput("合成申请草稿")
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        val textLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("boundary-request-text").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(textLayouts) }
        assertEquals("Focused input follows paired ink", Color(0xFF111111), textLayouts.single().layoutInput.style.color)
        val fieldPixels = compose.onNodeWithTag("boundary-request-text").captureToImage().toPixelMap()
        var darkBorder = 0
        for (x in 0 until (actualDensity * 3).roundToInt().coerceAtMost(fieldPixels.width))
            for (y in fieldPixels.height / 3 until fieldPixels.height * 2 / 3) {
                val c = fieldPixels[x, y]
                if (c.red < .3f && c.green < .3f && c.blue < .3f) darkBorder++
            }
        assertTrue("Focused border stays visible on white paper", darkBorder > 5)
        screenshot("boundary-request-dialog", "boundary-theme-large-dialog.png")
        val bounds = compose.onNodeWithTag("boundary-request-dialog").fetchSemanticsNode().boundsInRoot
        File(context.getExternalFilesDir(null), "boundary-theme-dialog-dimensions.json").writeText(
            """{"widthPx":${bounds.width},"widthDp":${bounds.width / actualDensity},"fontScale":1.6,"parentCardWidthDp":300}""")
        compose.onNodeWithText("提交申请").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("剩余申请次数 3/3").assertExists()
        compose.runOnIdle { assertEquals(1, submitted) }
        compose.onNodeWithText("申请继续").performClick()
        compose.onNodeWithText("合成申请草稿").assertExists()
        compose.onNodeWithText("返回").performScrollTo().performClick()
        compose.runOnIdle {
            f.host.update(f.owner) { old -> old.copy(conversations = old.conversations.mapValues { (_, pause) ->
                pause.copy(until = System.currentTimeMillis() - 1)
            }) }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithText("恢复的原输入框").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("boundary-pause").assertDoesNotExist()
        compose.onNodeWithText("恢复的原输入框").assertIsDisplayed()
    }
}
