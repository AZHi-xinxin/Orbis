package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.LocalThemeImageReadiness
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Synthetic alpha frame through the same wrappers used by the navigation sheet and drawer. */
class OrbisPaperOverlayDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun paperEdgesRevealTheUnderlyingPageAndOrdinarySurfacesKeepTheirBackdrop() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val paper = Color(0xFFE2CD9B)
        val underneath = Color(0xFF315F8B)
        val asset = "0".repeat(64) + ".png"
        val file = File(context.cacheDir, "overlay-alpha-fixture.png")
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        for (y in 14 until 114) for (x in 14 until 114) bitmap.setPixel(x, y, 0xFFE2CD9B.toInt())
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val frame = ThemeImageFrame(asset = asset, mode = "nineSlice", inset = .2f, edgeDp = 24f)
        val role = mutableStateOf("navigation")
        val framed = mutableStateOf(true)
        val opacity = mutableStateOf(1f)
        val images = mutableStateMapOf<Any, State<Boolean>>()
        var clicks = 0
        compose.setContent { MaterialTheme {
            val body = ThemePackage(name = "透明边回归", colors = ThemeColors(background = "#FFFFFF"),
                interfaceTheme = ThemeInterface(surface = ThemeSurface(opacity = opacity.value,
                    imageFrame = frame.takeIf { framed.value })))
            CompositionLocalProvider(LocalInterfaceTheme provides ChatTheme(body, null,
                assets = mapOf(asset to file.absolutePath)), LocalThemeImageReadiness provides images) {
                Box(Modifier.size(180.dp).background(underneath).testTag("overlay")) {
                    OrbisInterfaceOverlayCanvas(role.value, Modifier.fillMaxSize()) {
                        OrbisInterfaceSurface(role.value, Modifier.fillMaxSize(), color = paper) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                TextButton({ clicks++ }, Modifier.testTag("overlay-action")) { Text("关闭") }
                                Box(Modifier.align(Alignment.TopCenter).padding(top = 40.dp).size(10.dp)
                                    .background(Color.Red).testTag("foreground"))
                            }
                        }
                    }
                }
            }
        } }
        for (target in listOf("navigation", "drawer")) for (alpha in listOf(1f, .55f)) {
            compose.runOnIdle { role.value = target; framed.value = true; opacity.value = alpha }
            compose.waitUntil(10000) { images.isNotEmpty() && images.values.all { it.value } }
            compose.waitForIdle()
            val pixels = compose.onNodeWithTag("overlay").captureToImage().toPixelMap()
            assertColorNear(underneath, pixels[2, 2])
            assertColorNear(underneath, pixels[pixels.width / 2, 2])
            assertColorNear(underneath, pixels[2, pixels.height / 2])
            assertColorNear(paper.copy(alpha = alpha).compositeOver(underneath),
                pixels[pixels.width / 4, pixels.height / 2])
            val ink = compose.onNodeWithTag("foreground").captureToImage().toPixelMap()
            assertColorNear(Color.Red, ink[ink.width / 2, ink.height / 2])
            compose.onNodeWithTag("overlay-action").performClick()
        }
        compose.runOnIdle { framed.value = false; opacity.value = .55f }
        compose.waitForIdle()
        val ordinary = compose.onNodeWithTag("overlay").captureToImage().toPixelMap()
        assertColorNear(Color.White, ordinary[2, 2])
        assertColorNear(paper.copy(alpha = .55f).compositeOver(Color.White),
            ordinary[ordinary.width / 4, ordinary.height / 2])
        compose.runOnIdle { assertEquals(4, clicks) }
    }

    private fun assertColorNear(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, .025f)
        assertEquals(expected.green, actual.green, .025f)
        assertEquals(expected.blue, actual.blue, .025f)
    }
}
