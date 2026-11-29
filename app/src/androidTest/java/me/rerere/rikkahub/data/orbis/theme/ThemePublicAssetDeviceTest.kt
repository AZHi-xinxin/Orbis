package me.rerere.rikkahub.data.orbis.theme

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
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.visual.withVisualPreview
import me.rerere.rikkahub.data.orbis.market.CreationLocalLibrary
import me.rerere.rikkahub.data.orbis.market.CreationLocalManagement
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThemePublicAssetDeviceTest {
    @Test fun bundledCatalogReturnsOnePageAndImportsOneRasterWhileVectorStaysData() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        check(base.packageName.endsWith(".bodylab"))
        val root = File(base.cacheDir, "public-catalog-check-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = root
            override fun getApplicationContext(): Context = this
        }
        try {
            val catalog = context.assets.open(THEME_PUBLIC_CATALOG_ASSET).bufferedReader().use { parseThemePublicAssetCatalog(it.readText()) }
            val image = catalog.item("SB001", catalog.version)
            val vector = catalog.item("SB075", catalog.version)
            val page = catalog.sheet(catalog.page(0))
            val fixtures = mapOf(page.url to "contact-sheet-00.jpg", image.sourceUrl to "autumn-courtyard--paper.png",
                vector.sourceUrl to "line-cat-sticker.json")
            val fetched = mutableListOf<String>()
            val store = ThemeRepository(File(root, "orbis-themes/synthetic-owner"))
            val draft = store.write(themeJson.encodeToString(ThemePackage(name = "合成原主题")))
            val published = store.publish(draft.id, draft.revision)
            store.confirm(ThemeRef(published.id, published.revision))
            val before = store.snapshot()
            val access = createThemePublicAssetAccess(context, { store }, { true }, true, fetchFile = { file ->
                fetched += file.url
                val filename = checkNotNull(fixtures[file.url]) { "unexpected_batch_download" }
                instrumentation.context.assets.open("orbis-public-catalog-smoke/$filename").use { it.readBytes() }
            }, owner = "synthetic-owner")
            val tool = withVisualPreview(themeTool({ store }, { true }, publicAssets = access), true) {
                error("catalog_is_not_a_theme_render")
            }
            val overview = tool.execute(buildJsonObject { put("action", "assets_catalog"); put("page", 0); put("preview", true) })
            val attached = overview.filterIsInstance<UIMessagePart.Image>().single()
            val pageFile = File(checkNotNull(Uri.parse(attached.url).path))
            page.verify(pageFile.readBytes())
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(pageFile.path, bounds)
            assertEquals(page.width, bounds.outWidth); assertEquals(page.height, bounds.outHeight)
            assertEquals(listOf(page.url), fetched); assertTrue(store.assets().isEmpty())
            // Re-viewing a page uses only its verified local preview; no original files are prefetched.
            tool.execute(buildJsonObject { put("action", "assets_catalog"); put("page", 0) })
            assertEquals(listOf(page.url), fetched)
            suspend fun download(id: String) = receipt(tool.execute(buildJsonObject {
                put("action", "assets_download"); put("asset_id", id); put("catalog_version", catalog.version)
            }))
            val imported = download("SB001")
            val asset = imported["asset"]!!.jsonPrimitive.content
            assertEquals("${image.sha256}.png", asset)
            image.file().verify(store.asset(asset).readBytes())
            validateThemePublicAssetImage(image.file(), store.asset(asset).readBytes())
            assertEquals(listOf(asset), store.assets())
            val definition = download("SB075")
            assertEquals("downloaded_not_imported", definition["status"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(false), definition["imported"])
            assertEquals(JsonPrimitive(true), imported["saved_locally"])
            assertEquals(JsonPrimitive(true), definition["saved_locally"])
            themeJson.decodeFromJsonElement<ThemeSticker>(definition["definition"]!!).validate()
            assertTrue("travel" in definition["definition"]!!.jsonObject)
            assertEquals(listOf(page.url, image.sourceUrl, vector.sourceUrl), fetched)
            assertEquals(listOf(asset), store.assets())
            assertEquals(before, store.snapshot())
            val reopened = CreationLocalManagement(CreationLocalLibrary(context, "synthetic-owner"))
            assertEquals(2, reopened.downloads().size)
            assertTrue(reopened.downloads().all { it.completed && it.available })
            val local = reopened.installed()
            assertEquals(setOf("image", "vector"), local.map { it.installation.kind }.toSet())
            assertEquals(setOf("CC0-1.0", "MIT"), local.map { it.installation.metadata.license }.toSet())
            val savedVector = local.single { it.installation.kind == "vector" }
            assertEquals(themeJson.decodeFromJsonElement<ThemeSticker>(definition["definition"]!!),
                reopened.vectorDefinition(savedVector.installation.id, savedVector.expectedSnapshot))
            assertTrue(CreationLocalManagement(CreationLocalLibrary(context, "other-owner")).installed().isEmpty())
        } finally { root.deleteRecursively() }
    }

    private fun receipt(parts: List<UIMessagePart>) = Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject
}
