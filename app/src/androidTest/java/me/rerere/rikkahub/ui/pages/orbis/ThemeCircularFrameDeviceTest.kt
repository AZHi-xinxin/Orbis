package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class ThemeCircularFrameDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun rectangularPaperCannotLeakOutsideCircularControl() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val file = File(context.cacheDir, "synthetic-solid-paper.png")
        Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(240,220,180))
            // A folded/dark paper rim must not survive inside the circular dial.
            for (x in 0 until 32) for (y in 0 until 32) {
                if (x < 6 || x >= 26 || y < 6 || y >= 26) setPixel(x,y,android.graphics.Color.RED)
            }
            file.outputStream().use { compress(Bitmap.CompressFormat.PNG,100,it) }
            recycle()
        }
        val theme = ChatTheme(ThemePackage(name="圆形裁切测试"),null,assets=mapOf(file.name to file.absolutePath))
        val surface = ThemeSurface(radius=16,imageFrame=ThemeImageFrame(file.name))
        val images = mutableStateMapOf<Any,State<Boolean>>()
        compose.setContent {
            CompositionLocalProvider(LocalThemeImageReadiness provides images) {
                Row {
                    listOf("circle" to CircleShape,"paper" to RoundedCornerShape(16.dp)).forEach { (tag,shape) ->
                        Box(Modifier.size(80.dp).background(Color(0xFF203050)).testTag(tag)) {
                            ThemeSurfaceContainer(theme,surface,Modifier.fillMaxSize(),shape,16,
                                Color.Red,Color.Black,BorderStroke(2.dp,Color(0xFF795C3B))) {}
                        }
                    }
                }
            }
        }
        compose.waitUntil(10000) { images.isNotEmpty() && images.values.all { it.value } }
        compose.waitForIdle()
        val circle = compose.onNodeWithTag("circle").captureToImage().toPixelMap()
        val paper = compose.onNodeWithTag("paper").captureToImage().toPixelMap()
        val edge = (circle.width * .05f).toInt()
        for (x in listOf(edge,circle.width-1-edge)) for (y in listOf(edge,circle.height-1-edge)) {
            assertTrue("Circular frame exposes the backdrop at each corner",circle[x,y].blue > circle[x,y].red)
            assertTrue("Rectangular paper retains its own outline",paper[x,y].red > .9f)
        }
        assertTrue("Actual image loaded at the circle center",circle[circle.width/2,circle.height/2].green > .8f)
        assertTrue("No square paper rim inside the circular dial",circle[circle.width/2,(circle.height*.15f).toInt()].green > .8f)
    }
}
