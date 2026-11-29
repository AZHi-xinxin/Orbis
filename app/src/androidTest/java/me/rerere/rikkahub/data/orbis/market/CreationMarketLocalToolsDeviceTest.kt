package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CreationMarketLocalToolsDeviceTest {
    @Test fun actualLocalPngIsReturnedIntactAndNonVisionStaysMetadataOnly() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName.endsWith(".bodylab"))
        val root = File(base.cacheDir, "creation-local-tool-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = root
            override fun getApplicationContext(): Context = this
        }
        try {
            val bitmap = Bitmap.createBitmap(23, 17, Bitmap.Config.ARGB_8888)
            val bytes = try {
                bitmap.eraseColor(Color.TRANSPARENT); bitmap.setPixel(7, 9, Color.argb(170, 30, 90, 140))
                ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
            } finally { bitmap.recycle() }
            val library = CreationLocalLibrary(context, "synthetic_local_owner")
            val prepared = library.prepareFile(bytes, CreationMetadata("本机透明素材", "原生图片回执检查"))
            val importer = CreationImporter(library); importer.importNew(importer.inspect(prepared))
            val row = CreationLocalManagement(library).installed().single()
            val request = CreationMarketRequest("local_read", installationId = row.installation.id, expectedSnapshot = row.expectedSnapshot)
            val before = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to creationSha(it.readBytes()) }
            val access = CreationMarketLocalAccess(library) { true }
            val output = access.execute(request, true)
            val image = output.filterIsInstance<UIMessagePart.Image>().single()
            val decoded = Base64.getDecoder().decode(image.url.substringAfter(','))
            assertArrayEquals(bytes, decoded)
            val returned = BitmapFactory.decodeByteArray(decoded, 0, decoded.size)
            try { assertEquals(23, returned.width); assertEquals(17, returned.height); assertEquals(170, Color.alpha(returned.getPixel(7, 9))); assertEquals(0, Color.alpha(returned.getPixel(0, 0))) }
            finally { returned.recycle() }
            val metadataOnly = access.execute(request, false)
            assertTrue(metadataOnly.none { it is UIMessagePart.Image })
            val receipt = Json.parseToJsonElement((metadataOnly.first() as UIMessagePart.Text).text).jsonObject
            assertEquals("model_has_no_image_input", receipt["preview_status"]!!.jsonPrimitive.content)
            assertEquals(before, root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to creationSha(it.readBytes()) })
        } finally { root.deleteRecursively() }
    }
}
