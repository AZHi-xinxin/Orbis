package me.rerere.rikkahub.data.orbis.plugins

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginZipPackageTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun sampleManifest(name: String = "star_diary") = PluginManifest(
        name = name,
        title = "星光手账",
        summary = "带静态资源的页面插件",
        introduction = "演示 ZIP 分发与静态资源加载。",
        code = "return { ok: true };",
        pageHtml = "<html><body><img src='/assets/img/hero.png'></body></html>",
    )

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun legacyJsonImportStillWorksThroughDecodePluginImport() {
        val manifest = sampleManifest()
        val json = encodePluginPackage(manifest).toByteArray(Charsets.UTF_8)
        val decoded = decodePluginImport(json.inputStream())
        assertFalse(decoded.fromZip)
        assertEquals(manifest, decoded.manifest)
        assertTrue(decoded.assets.isEmpty())
    }

    @Test
    fun zipRoundTripWithAssetsAndWrapperFolderWorksCleanly() {
        val manifest = sampleManifest()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val cssBytes = "body { color: #333; }".toByteArray(Charsets.UTF_8)

        val zipped = encodePluginZip(
            manifest = manifest,
            assets = mapOf(
                "img/hero.png" to pngBytes,
                "styles/theme.css" to cssBytes,
            ),
        )
        val roundTrip = decodePluginImport(zipped.inputStream())
        assertTrue(roundTrip.fromZip)
        assertEquals(manifest, roundTrip.manifest)
        assertEquals(setOf("img/hero.png", "styles/theme.css"), roundTrip.assets.keys)
        assertArrayEquals(pngBytes, roundTrip.assets.getValue("img/hero.png"))
        assertArrayEquals(cssBytes, roundTrip.assets.getValue("styles/theme.css"))

        // Also accept a single wrapper folder + macOS metadata + README.md
        val wrapped = buildZip(
            mapOf(
                "star-bundle/manifest.json" to encodePluginPackage(manifest).toByteArray(Charsets.UTF_8),
                "star-bundle/assets/img/hero.png" to pngBytes,
                "star-bundle/README.md" to "hello".toByteArray(Charsets.UTF_8),
                "__MACOSX/star-bundle/._manifest.json" to byteArrayOf(0, 1, 2),
                "star-bundle/.DS_Store" to byteArrayOf(9, 9),
            ),
        )
        val fromWrapped = decodePluginImport(wrapped.inputStream())
        assertTrue(fromWrapped.fromZip)
        assertEquals(manifest, fromWrapped.manifest)
        assertEquals(setOf("img/hero.png"), fromWrapped.assets.keys)
    }

    @Test
    fun zipRejectsPathTraversalStrayFilesAndMissingOrDuplicateManifests() {
        val manifestJson = encodePluginPackage(sampleManifest()).toByteArray(Charsets.UTF_8)

        // Zip-Slip path traversal
        val traversal = buildZip(
            mapOf(
                "demo.orbis-plugin.json" to manifestJson,
                "assets/../secret.txt" to "nope".toByteArray(),
            ),
        )
        assertThrows(PluginFormatException::class.java) { decodePluginImport(traversal) }

        // Backslash path
        val backslash = buildZip(
            mapOf(
                "demo.orbis-plugin.json" to manifestJson,
                "assets\\a.png" to byteArrayOf(1, 2),
            ),
        )
        assertThrows(PluginFormatException::class.java) { decodePluginImport(backslash) }

        // Stray file outside assets/
        val stray = buildZip(
            mapOf(
                "demo.orbis-plugin.json" to manifestJson,
                "extra/script.sh" to "echo hi".toByteArray(),
            ),
        )
        assertThrows(PluginFormatException::class.java) { decodePluginImport(stray) }

        // Missing manifest
        val missingManifest = buildZip(mapOf("assets/a.png" to byteArrayOf(1, 2)))
        assertThrows(PluginFormatException::class.java) { decodePluginImport(missingManifest) }

        // Duplicate manifests
        val dupManifest = buildZip(
            mapOf(
                "a.orbis-plugin.json" to manifestJson,
                "manifest.json" to manifestJson,
            ),
        )
        assertThrows(PluginFormatException::class.java) { decodePluginImport(dupManifest) }
    }

    @Test
    fun pluginAssetsIsolatesVersionsSupportsRollbackAndSharedWorkspaceAssets() {
        val assetsDir = File(temp.root, "orbis-plugins/owner/assets/p1")
        val store = PluginAssets(assetsDir)

        val v1Logo = "v1-logo".toByteArray()
        val v2Logo = "v2-logo".toByteArray()
        val sharedBg = "shared-bg".toByteArray()

        store.writeVersionAssets(1, mapOf("logo.svg" to v1Logo))
        store.writeSharedAsset("bg.webp", sharedBg)
        store.writeVersionAssets(2, mapOf("logo.svg" to v2Logo, "sub/font.woff2" to byteArrayOf(7, 8)))

        // Version 1 keeps its own logo on rollback while still reading shared workspace asset.
        assertArrayEquals(v1Logo, store.resolveForVersion(1, "logo.svg")!!.readBytes())
        assertArrayEquals(sharedBg, store.resolveForVersion(1, "bg.webp")!!.readBytes())
        assertNull(store.resolveForVersion(1, "sub/font.woff2"))

        // Version 2 gets updated logo + new asset + shared asset.
        assertArrayEquals(v2Logo, store.resolveForVersion(2, "logo.svg")!!.readBytes())
        assertArrayEquals(sharedBg, store.resolveForVersion(2, "bg.webp")!!.readBytes())
        assertNotNull(store.resolveForVersion(2, "sub/font.woff2"))
        assertEquals(listOf("bg.webp", "logo.svg", "sub/font.woff2"), store.listForVersion(2))

        // Removal of shared asset leaves version assets untouched.
        assertTrue(store.removeSharedAsset("bg.webp"))
        assertNull(store.resolveForVersion(1, "bg.webp"))
        assertArrayEquals(v1Logo, store.resolveForVersion(1, "logo.svg")!!.readBytes())

        // deleteAll removes entire plugin asset tree cleanly.
        store.deleteAll()
        assertFalse(assetsDir.exists())
    }

    @Test
    fun copyNameSuggestionAndWorkspaceNameSanitizerAndMimeTypesAreValid() {
        val copy1 = suggestPluginCopyName("star_diary", setOf("star_diary"))
        assertEquals("star_diary_copy", copy1)
        val copy2 = suggestPluginCopyName("star_diary", setOf("star_diary", "star_diary_copy"))
        assertEquals("star_diary_2", copy2)

        val longName = "a".repeat(40)
        val longCopy = suggestPluginCopyName(longName, setOf(longName))
        assertTrue(longCopy.length <= 40)
        assertTrue(longCopy.matches(Regex("[a-z][a-z0-9_]{0,39}")))

        val sanitized = sanitizeWorkspaceAssetName("我的 背景 (1).PNG")
        assertTrue(sanitized.endsWith(".png"))
        assertEquals(sanitized, validatePluginAssetPath(sanitized))

        assertEquals("image/svg+xml", pluginAssetMimeType("icons/star.svg"))
        assertEquals("image/webp", pluginAssetMimeType("bg.webp"))
        assertEquals("font/woff2", pluginAssetMimeType("fonts/ui.woff2"))
        assertEquals("application/javascript", pluginAssetMimeType("app.mjs"))
        assertEquals("audio/mpeg", pluginAssetMimeType("bgm.mp3"))
    }
}
