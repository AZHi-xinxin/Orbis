package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional, explicitly pushed public release fixtures; never reads the human application's files. */
class CreationPublicDemosDeviceTest {
    @Test fun explicitlySuppliedPublicPackagesDecodeAndImportWithActualAndroidModels() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName.endsWith(".bodylab"))
        val fixtures = File(base.cacheDir, "public-market-demos")
        val index = File(fixtures, "index.json")
        assumeTrue("Only the explicit public-demo verification run supplies these files", index.isFile)
        val rows = creationJson.parseToJsonElement(index.readText()).jsonArray
        assertEquals(5, rows.size)
        val root = File(base.cacheDir, "market-demo-import-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = root
            override fun getApplicationContext(): Context = this
        }
        try {
            val library = CreationLocalLibrary(context, "public-demos")
            val importer = CreationImporter(library)
            rows.forEach { value ->
                val item = value.jsonObject; val name = item.getValue("filename").jsonPrimitive.content
                require(name.matches(Regex("[a-z0-9_.-]+\\.zip")))
                val bytes = File(fixtures, name).readBounded(CREATION_PACKAGE_BYTES)
                assertEquals(item.getValue("sha256").jsonPrimitive.content, creationSha(bytes))
                val prepared = library.rememberDownloaded(library.prepareFile(bytes))
                assertTrue(prepared.title.startsWith("【示范】"))
                val result = importer.importNew(importer.inspect(prepared))
                assertFalse(result.applied); assertFalse(result.enabled)
                result.assetNames.forEach { assertTrue(library.themes.asset(it).isFile) }
            }
            assertEquals(24, library.themes.assets().size)
            assertEquals(2, library.plugins.snapshot().entries.size)
            assertTrue(library.plugins.snapshot().entries.all { !it.enabled && it.activeVersion == null && it.latest().body.permissions.isEmpty() })
            assertEquals(26, CreationLocalManagement(library).installed().size)
            assertEquals(5, CreationLocalManagement(library).downloads().count { it.completed })
            assertNull(library.themes.snapshot().active)
        } finally { root.deleteRecursively() }
    }
}
