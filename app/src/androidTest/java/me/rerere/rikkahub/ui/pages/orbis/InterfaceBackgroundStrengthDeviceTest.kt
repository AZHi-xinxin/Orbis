package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.LocalThemeImageReadiness
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class InterfaceBackgroundStrengthDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun themeStudioSliderSavesAndResetRestoresAuthoredSurface() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "interface-ui-${UUID.randomUUID()}").canonicalFile
        try {
            val store = ThemeRepository(root.resolve("orbis-themes/owner"))
            val draft = store.write("""{"name":"后台背景调节","interface":{"card":{"opacity":0.8}}}""")
            val published = store.publish(draft.id, draft.revision)
            val ref = ThemeRef(draft.id, published.revision)
            store.confirm(ref)
            compose.setContent {
                CompositionLocalProvider(LocalSettings provides Settings()) {
                    MaterialTheme {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { ThemePackageManagerContent(store) }
                    }
                }
            }
            compose.waitUntil(5000) { compose.onAllNodesWithTag("theme-interface-background-strength").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("theme-interface-background-strength").performScrollTo()
                .performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(.5f)) }
            compose.waitUntil(5000) { store.snapshot().interfaceBackgroundStrength[ref.id] == .5f }
            assertEquals(.4f, store.snapshot().displayBody()!!.interfaceTheme!!.card!!.opacity, 0f)
            assertEquals(.8f, store.snapshot().resolve()!!.interfaceTheme!!.card!!.opacity, 0f)
            compose.onNodeWithTag("theme-interface-background-strength-reset").performScrollTo().performClick()
            compose.waitUntil(5000) { store.snapshot().interfaceBackgroundStrength.isEmpty() }
            assertEquals(store.snapshot().resolve(), store.snapshot().displayBody())
        } finally { root.deleteRecursively() }
    }

    @Test fun imageFrameStrengthRevealsBackdropWhileForegroundRemainsOpaque() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File(context.cacheDir, "interface-frame-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        try {
            val asset = "a".repeat(64) + ".png"
            val authored = ThemePackage(name = "透明纸张", assets = listOf(asset),
                interfaceTheme = ThemeInterface(card = ThemeSurface(opacity = .8f, imageFrame = ThemeImageFrame(asset))))
            val strength = mutableFloatStateOf(.5f)
            val ready = mutableStateMapOf<Any, State<Boolean>>()
            val backdrop = Color(0xFF335577)
            compose.setContent {
                MaterialTheme {
                    val displayed = authored.withInterfaceBackgroundStrength(strength.floatValue)
                    CompositionLocalProvider(
                        LocalInterfaceTheme provides ChatTheme(displayed, null, assets = mapOf(asset to image.absolutePath)),
                        LocalThemeImageReadiness provides ready,
                    ) {
                        Box(Modifier.size(120.dp).background(backdrop).testTag("interface-strength-canvas")) {
                            OrbisInterfaceSurface("card", Modifier.fillMaxSize(), color = Color.White, contentColor = Color.Red) {
                                Box(Modifier.fillMaxSize()) {
                                    Box(Modifier.size(12.dp).align(Alignment.Center).background(Color.Red))
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5000) { ready.isNotEmpty() && ready.values.all { it.value } }
            fun checkColors(expected: Color) {
                val pixels = compose.onNodeWithTag("interface-strength-canvas").captureToImage().toPixelMap()
                val background = pixels[pixels.width / 3, pixels.height / 3]
                assertEquals(expected.red, background.red, .03f)
                assertEquals(expected.green, background.green, .03f)
                assertEquals(expected.blue, background.blue, .03f)
                val foreground = pixels[pixels.width / 2, pixels.height / 2]
                assertEquals(1f, foreground.red, .01f)
                assertEquals(0f, foreground.green, .01f)
                assertEquals(0f, foreground.blue, .01f)
            }
            checkColors(Color.White.copy(alpha = .4f).compositeOver(backdrop))
            compose.runOnIdle { strength.floatValue = 0f }
            checkColors(backdrop)
            compose.runOnIdle { strength.floatValue = 1f }
            checkColors(Color.White.copy(alpha = .8f).compositeOver(backdrop))
        } finally { image.delete() }
    }
}
