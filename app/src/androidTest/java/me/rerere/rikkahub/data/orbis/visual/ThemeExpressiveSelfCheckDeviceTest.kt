package me.rerere.rikkahub.data.orbis.visual

import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThemeExpressiveSelfCheckDeviceTest {
    @Test fun actualSelfCheckReturnsTwoDistinctTextFramesWithoutChangingAuthoredTheme() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName.endsWith(".bodylab"))
        val root = File(base.cacheDir, "expressive-check-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = root
            override fun getApplicationContext(): Context = this
        }
        try {
            val assistant = Assistant(name = "合成预览助手")
            val store = openThemes(context, assistant.id.toString())
            val body = ThemePackage(name = "合成文字动效", expression = ThemeExpression(
                textStyles = mapOf("focus" to ThemeExpressiveTextStyle(scale = 1.3f, shake = .25f, color = "#AD3454")),
                textVariation = ThemeTextVariation(minScale = .8f, maxScale = 1.4f, seed = 19, refreshMs = 250),
            ))
            val entry = store.write(themeJson.encodeToString(body))
            val before = store.snapshot()
            val parts = renderVisualPreview(context, assistant, Settings(), VisualPreviewRequest("orbis_theme",
                buildJsonObject { put("action", "write") },
                buildJsonObject { put("id", entry.id); put("revision", entry.revision) }, 0))
            val images = parts.filterIsInstance<UIMessagePart.Image>()
            assertEquals(2, images.size)
            val captions = parts.filterIsInstance<UIMessagePart.Text>()
            assertTrue(captions.first().text.contains("0ms")); assertTrue(captions.last().text.contains("1000ms"))
            val files = images.map { File(Uri.parse(it.url).path!!) }
            val a = BitmapFactory.decodeFile(files[0].path)
            val b = BitmapFactory.decodeFile(files[1].path)
            try {
                assertNotNull(a); assertNotNull(b)
                assertFalse("Fixed 0/1000ms must reach the real text renderer", a.sameAs(b))
                files.forEachIndexed { index, file -> file.copyTo(File(base.cacheDir, "axu-expressive-selfcheck-$index.png"), overwrite = true) }
            } finally { a?.recycle(); b?.recycle() }
            assertEquals(before, store.snapshot())
            assertNull(store.snapshot().active)
        } finally { root.deleteRecursively() }
    }
}
