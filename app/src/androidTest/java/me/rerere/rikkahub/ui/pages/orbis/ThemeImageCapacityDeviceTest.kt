package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class ThemeImageCapacityDeviceTest {
    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    @Test fun humanWallpaperAndAiImportWorkPastThirtyWithoutChangingPermissionsOrOldImages() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val root = File(inst.targetContext.cacheDir, "theme-capacity-${UUID.randomUUID()}").canonicalFile
        try {
            val store = ThemeRepository(root.resolve("orbis-themes/owner"))
            val oldImages = (0 until 30).associate { i ->
                val bytes = png(0xff000000.toInt() or i)
                importThemeImage(store, bytes) to bytes.toList()
            }
            val old = store.prepareMaterialPreset(MaterialThemePreset.FROSTED, oldImages.keys.first())
            store.confirm(old)
            val style = store.snapshot().resolve()!!
            // Same image validation and transaction used by the human document picker.
            val humanImage = importThemeImage(store, png(0xffff0000.toInt()))
            val humanRef = store.setMaterialBackground(old, humanImage)
            assertEquals(humanImage, store.snapshot().resolve()!!.background.asset)
            assertEquals(style.bubbles, store.snapshot().resolve()!!.bubbles)
            val tool = themeTool({ store }, { true }) { path ->
                assertEquals("/workspace/new-background.png", path)
                png(0xff00ff00.toInt())
            }
            suspend fun call(args: JsonObject) = Json.parseToJsonElement(
                (tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
            val imported = call(buildJsonObject { put("action", "import_asset"); put("path", "/workspace/new-background.png") })
            assertTrue(imported["ok"]!!.jsonPrimitive.boolean)
            val aiImage = imported["asset"]!!.jsonPrimitive.content
            val draft = call(buildJsonObject {
                put("action", "write")
                put("body", """{"name":"新背景","background":{"type":"image","asset":"$aiImage"},"assets":["$aiImage"]}""")
            })
            assertTrue(draft["ok"]!!.jsonPrimitive.boolean)
            val published = call(draft["next_call"]!!.jsonObject)
            assertTrue(published["ok"]!!.jsonPrimitive.boolean)
            val applied = call(published["next_call"]!!.jsonObject)
            assertEquals("awaiting_human_preview", applied["status"]!!.jsonPrimitive.content)
            assertEquals(humanRef, store.snapshot().active)
            store.confirm(store.snapshot().pending!!)
            val reopened = ThemeRepository(root.resolve("orbis-themes/owner"))
            assertEquals(aiImage, reopened.snapshot().resolve()!!.background.asset)
            assertEquals(32, reopened.assets().size)
            oldImages.forEach { (name, bytes) -> assertEquals(bytes, reopened.asset(name).readBytes().toList()) }
            reopened.revert()
            assertEquals(humanImage, reopened.snapshot().resolve()!!.background.asset)
            assertFalse(reopened.snapshot().allowAiApply)
        } finally { root.deleteRecursively() }
    }

    @Test fun realToolReportsDiskFullWithoutMutatingThemeOrRemovingImages() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val root = File(inst.targetContext.cacheDir, "theme-full-${UUID.randomUUID()}").canonicalFile
        try {
            val store = ThemeRepository(root.resolve("orbis-themes/owner")) { 0 }
            val before = store.snapshot()
            val tool = themeTool({ store }, { true }) { png(0xff0000ff.toInt()) }
            val result = Json.parseToJsonElement((tool.execute(buildJsonObject {
                put("action", "import_asset"); put("path", "/workspace/background.png")
            }).single() as UIMessagePart.Text).text).jsonObject
            assertEquals("theme_storage_full", result["code"]!!.jsonPrimitive.content)
            assertTrue(result["message"]!!.jsonPrimitive.content.contains("可用存储空间不足"))
            assertEquals(before, store.snapshot())
            assertTrue(store.assets().isEmpty())
        } finally { root.deleteRecursively() }
    }
}
