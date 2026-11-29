package me.rerere.rikkahub.data.orbis.visual

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.ui.pages.orbis.OrbisGalleryWebView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.ai.ui.UIMessagePart

@RunWith(AndroidJUnit4::class)
class VisualPreviewDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun nativePaletteToolRendererReturnsRealPngWithoutChangingHumanSelection() = runBlocking<Unit> {
        val assistant=Assistant(name="合成设计者")
        val theme=ThemeNativeDefinition("合成海盐色盘","#446688").theme(assistant.id.toString())
        val settings=Settings(themeId="builtin-test-selection")
        val request=VisualPreviewRequest("orbis_theme",buildJsonObject {put("action","native_write")},
            buildJsonObject {put("native_theme",themeJson.encodeToJsonElement(theme))},0)
        val parts=renderVisualPreview(context,assistant,settings,request)
        val file=File(android.net.Uri.parse(parts.filterIsInstance<UIMessagePart.Image>().single().url).path!!)
        try {
            val bitmap=android.graphics.BitmapFactory.decodeFile(file.path)
            assertNotNull(bitmap);assertEquals(1080,bitmap.width);assertEquals(2280,bitmap.height)
            assertEquals("builtin-test-selection",settings.themeId)
            assertTrue(parts.filterIsInstance<UIMessagePart.Text>().single().text.contains("实际") || parts.filterIsInstance<UIMessagePart.Text>().single().text.contains("原生"))
            File(context.cacheDir,"axu-preview-native-palette.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
            bitmap.recycle()
        } finally {file.delete()}
    }
    @Test fun nativeRendererProducesActualColoredPixelsWithoutAnActivity() = runBlocking<Unit> {
        val bitmap=OffscreenVisualRenderer.render(context,heightDp=240) { ready,_ ->
            MaterialTheme {
                Column(Modifier.fillMaxSize().background(Color(0xFF184B70)).padding(20.dp)) {
                    Text("真实渲染 · 看图再改",color=Color.White)
                    Box(Modifier.size(80.dp).background(Color(0xFFFFC04D)))
                }
                LaunchedEffect(Unit) { delay(150);ready() }
            }
        }
        try {
            assertEquals(1080,bitmap.width);assertEquals(720,bitmap.height)
            val pixel=bitmap.getPixel(1000,600)
            assertTrue(AndroidColor.blue(pixel)>AndroidColor.red(pixel)+30)
            File(context.cacheDir,"axu-preview-native.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
        } finally {bitmap.recycle()}
    }
    @Test fun htmlUsesAcknowledgedChromiumFrameAndPrivateDisplayIsReleased() = runBlocking<Unit> {
        repeat(2) { index ->
            val bitmap=OffscreenVisualRenderer.render(context,heightDp=240) {ready,failed ->
                MaterialTheme { OrbisGalleryWebView("fixture-$index","""<meta name="viewport" content="width=device-width,initial-scale=1"><style>html,body{margin:0;height:100%;background:#56a07b;color:white}</style><h1>HTML 实际画面</h1><script>document.body.dataset.loaded='yes'</script>""",
                    Modifier.fillMaxSize(),onFailure=failed,onLoaded=ready) }
            }
            try {
                val pixel=bitmap.getPixel(1000,600)
                assertTrue(AndroidColor.green(pixel)>AndroidColor.red(pixel)+30)
                if(index==0)File(context.cacheDir,"axu-preview-html.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
            } finally {bitmap.recycle()}
        }
        val manager=context.getSystemService(android.content.Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        assertFalse(manager.displays.any {it.name=="Orbis-owned-artwork-preview"})
    }
}
