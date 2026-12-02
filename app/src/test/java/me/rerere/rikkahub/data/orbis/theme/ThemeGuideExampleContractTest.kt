package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.imageio.ImageIO

/** Exact public examples, not a test-only reconstruction of the importer. */
class ThemeGuideExampleContractTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun raw(name: String) = checkNotNull(javaClass.classLoader!!.getResourceAsStream("theme-guide-examples/$name")).use { it.readBytes() }
    private fun fixture(name: String): ByteArray = raw(name).also { bytes ->
        val hashes = themeJson.parseToJsonElement(raw("SHA256.json").toString(Charsets.UTF_8)).jsonObject
        assertEquals(hashes.getValue(name).jsonPrimitive.content, creationSha(bytes))
    }
    // Android BitmapFactory is unavailable in JVM tests. Decode each actual PNG using the JDK reader.
    private val inspect: (ByteArray) -> CreationImageInfo = { bytes ->
        assertTrue(bytes.take(8).toByteArray().contentEquals(byteArrayOf(0x89.toByte(),80,78,71,13,10,26,10)))
        val image = checkNotNull(ImageIO.read(bytes.inputStream()))
        CreationImageInfo(image.width, image.height, "image/png")
    }
    private fun themes(owner: String) = ThemeRepository(File(temporary.root, "orbis-themes/$owner")) { Long.MAX_VALUE }
    private fun library(owner: String) = CreationLocalLibrary(File(temporary.root, "orbis-creations/$owner"), themes(owner),
        PluginRepository(File(temporary.root, "orbis-plugins/$owner")), inspect)

    @Test fun sharedPaletteUsesRealPaletteBranchAndKeepsSeedsAndContextDecorations() {
        val result = parseLocalThemeFile(fixture("palette.json")) as LocalThemeFile.Palette
        assertEquals("月下星笺 · 系统色盘", result.theme.name)
        assertEquals(0xff55436bL, result.theme.primaryColorArgb)
        assertEquals(0xff8d7043L, result.theme.secondaryColorArgb)
        assertEquals(0xff476a75L, result.theme.tertiaryColorArgb)
        assertNotNull(result.theme.contextFrameJson)
        assertNotNull(result.theme.contextMeterJson)
        assertFalse(File(temporary.root, "orbis-themes").exists())
    }

    @Test fun sharedResourceFreeDesignSavesExactDraftWithoutApplyingOrInventingLicense() {
        val raw = fixture("light-theme.json")
        val parsed = parseLocalThemeFile(raw) as LocalThemeFile.Design
        assertNull(parsed.archive)
        assertEquals(parseTheme(raw.toString(Charsets.UTF_8)), parsed.body)
        assertTrue(parsed.body.assets.isEmpty())
        assertEquals(4, parsed.body.bubbles.roles().size)
        val store = themes("plain")
        val session = LocalThemeDesignImport(parsed, store) { error("JSON must not invent a creation license") }
        val id = session.save()
        val reopened = themes("plain").snapshot()
        assertEquals(parsed.body, reopened.entries.single { it.id == id }.draft)
        assertNull(reopened.active)
        assertFalse(reopened.allowAiApply)
        assertFalse(File(temporary.root, "orbis-creations").exists())
    }

    @Test fun sharedZipDecodesActualImagesAndImportsExactBytesCreditsWithoutApplying() {
        val raw = fixture("moon-letter.zip")
        val archive = decodeCreationPackage(raw, inspect)
        assertEquals("theme", archive.manifest.kind)
        assertEquals("CC0-1.0", archive.manifest.license)
        assertEquals("original", archive.manifest.provenance.type)
        assertEquals(3, archive.manifest.items.count { it.kind == "image" })
        assertEquals(4, archive.manifest.items.size)
        val parsed = parseLocalThemeFile(raw, inspect) as LocalThemeFile.Design
        assertEquals(archive.theme, parsed.body)
        assertEquals(archive.manifest, parsed.archive!!.manifest)
        val store = themes("zip")
        val before = store.snapshot()
        val session = LocalThemeDesignImport(parsed, store) { library("zip") }
        val id = session.save()
        assertEquals(id, session.save())
        val reopened = themes("zip")
        assertEquals(parsed.body, reopened.snapshot().entries.single { it.id == id }.draft)
        assertEquals(before.active, reopened.snapshot().active)
        assertEquals(before.allowAiApply, reopened.snapshot().allowAiApply)
        assertEquals(before.allowMoodEffects, reopened.snapshot().allowMoodEffects)
        parsed.body.assets.forEach { name ->
            assertArrayEquals(archive.files.getValue("assets/$name"), reopened.asset(name).readBytes())
        }
        val installed = library("zip").installations().single { it.kind == "theme" }
        assertEquals(archive.manifest.metadata(), installed.metadata)
        assertEquals(parsed.body.assets.toSet(), installed.assetCredits.keys)
        assertEquals(ThemeState(), themes("unrelated").snapshot())
    }
}
