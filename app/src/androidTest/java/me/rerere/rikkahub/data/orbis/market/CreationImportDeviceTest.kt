package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Runs only in the isolated test app. Never touches the human's installed Orbis data. */
@RunWith(AndroidJUnit4::class)
class CreationImportDeviceTest {
    private fun fixture(block: (Context, File) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName.endsWith(".bodylab"))
        val root = File(base.cacheDir, "creation-import-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = root
            override fun getApplicationContext(): Context = this
        }
        try { block(context, root) } finally { root.deleteRecursively() }
    }
    private fun metadata() = CreationMetadata("原生合成主题", "原生导入和透明图片回归")
    private fun transparentPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.TRANSPARENT); bitmap.setPixel(12, 12, Color.argb(120, 20, 80, 140))
            ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }
    private fun plugin(code: String = "return 1;") = PluginManifest("native_sample", "原生合成插件", "合成回归", "仅处理合成输入", code)
    private fun source(version: Int, id: String, packageHash: String) = CreationSourceRef("12345678-1234-4234-8234-123456789abc", version, id, packageHash, "CM000001")

    @Test fun realPngPackageReopensAsDraftWithoutChangingActiveThemeOrPrivateState() = fixture { context, root ->
        val from = CreationLocalLibrary(context, "source"); val to = CreationLocalLibrary(context, "destination")
        val png = transparentPng(); val asset = from.themes.importAsset(png, "png")
        val body = ThemePackage(name = "合成透明图", assets = listOf(asset), background = ThemeBackground(type = "image", asset = asset))
        from.themes.write(themeJson.encodeToString(body))
        // Files next to repositories must never be discovered by the portable exporter.
        File(root, "private-body.json").writeText("PRIVATE_BODY_DO_NOT_EXPORT")
        File(root, "private-grants.json").writeText("PRIVATE_GRANT_DO_NOT_EXPORT")
        val existing = to.themes.write(themeJson.encodeToString(ThemePackage(name = "当前原主题")))
        val pub = to.themes.publish(existing.id, existing.revision); to.themes.confirm(ThemeRef(pub.id, pub.revision))
        val before = to.themes.snapshot()
        val prepared = from.prepareCandidate(from.candidates().single { it.kind == "theme" }, metadata())
        assertEquals(setOf("theme.json", "assets/$asset"), prepared.archive.files.keys)
        assertFalse(prepared.archive.files.values.any { it.toString(Charsets.UTF_8).contains("PRIVATE_") })
        val selected = to.prepareDownloaded(prepared.manifest, prepared.archive.files, setOf("theme"), source(1, "theme", prepared.sha256))
        val reopened = CreationLocalLibrary(context, "destination")
        val pending = reopened.listPrepared().single(); assertEquals(selected.source, pending.source)
        val importer = CreationImporter(reopened); val receipt = importer.importNew(importer.inspect(pending))
        val after = reopened.themes.snapshot()
        assertEquals(before.copy(entries = after.entries), after)
        assertNotNull(after.entries.single { it.id == receipt.themeId }.draft)
        assertTrue(after.entries.single { it.id == receipt.themeId }.versions.isEmpty())
        assertArrayEquals(png, reopened.themes.asset(asset).readBytes())
        val bitmap = BitmapFactory.decodeFile(reopened.themes.asset(asset).path)
        try { assertEquals(24, bitmap.width); assertEquals(0, Color.alpha(bitmap.getPixel(0, 0))); assertEquals(120, Color.alpha(bitmap.getPixel(12, 12))) }
        finally { bitmap.recycle() }
        assertTrue(CreationLocalLibrary(context, "destination").listPrepared().isEmpty())
        assertFalse(receipt.applied); assertFalse(receipt.enabled)
    }

    @Test fun downloadedPluginStaysPendingAcrossRestartAndUpdatePreservesOldActiveVersion() = fixture { context, root ->
        val l = CreationLocalLibrary(context, "owner")
        fun download(version: Int): CreationPreparedPackage {
            val input = l.prepareFile(encodePluginPackage(plugin("return $version;")).toByteArray(), metadata())
            return l.prepareDownloaded(input.manifest, input.archive.files, setOf("plugin"), source(version, "plugin", input.sha256))
        }
        download(1)
        val reopened = CreationLocalLibrary(context, "owner")
        assertTrue(reopened.plugins.snapshot().entries.isEmpty())
        val pending = reopened.listPrepared().single(); val importer = CreationImporter(reopened)
        val first = importer.importNew(importer.inspect(pending))
        val proposed = reopened.plugins.snapshot().entries.single()
        assertEquals(first.pluginId, proposed.id); assertNull(proposed.activeVersion); assertFalse(proposed.enabled)
        val active = reopened.plugins.activate(proposed.id, proposed.revision, 1)
        val grants = File(root, "human-plugin-grants.json").apply { writeText("PRIVATE_EXISTING_GRANT") }; val grantBytes = grants.readBytes()
        val next = download(2); val plan = importer.inspect(next)
        importer.update(plan, plan.expectedLocalFingerprint)
        val after = CreationLocalLibrary(context, "owner").plugins.snapshot().entries.single()
        assertEquals(active.id, after.id); assertEquals(active.activeVersion, after.activeVersion)
        assertEquals(active.active(), after.active()); assertTrue(after.enabled); assertEquals(2, after.latest().number)
        assertArrayEquals(grantBytes, grants.readBytes())
        val export = reopened.prepareCandidate(reopened.candidates().single { it.kind == "plugin" }, metadata())
        assertEquals(setOf("plugin.json"), export.archive.files.keys)
        val native = export.archive.files.getValue("plugin.json").toString(Charsets.UTF_8)
        assertFalse(native.contains("PRIVATE_EXISTING_GRANT")); assertFalse(native.contains("activeVersion")); assertFalse(native.contains("runs"))
    }

    @Test fun malformedImageLeavesBothRepositoriesUnchanged() = fixture { context, _ ->
        val library = CreationLocalLibrary(context, "owner")
        val beforeThemes = library.themes.snapshot(); val beforePlugins = library.plugins.snapshot()
        assertThrows(Exception::class.java) { library.prepareFile("not a picture".toByteArray(), metadata()) }
        assertEquals(beforeThemes, library.themes.snapshot()); assertEquals(beforePlugins, library.plugins.snapshot())
        assertTrue(library.installations().isEmpty()); assertTrue(library.themes.assets().isEmpty())
    }

    @Test fun backendEncodedZipDecodesItsTransparentPngOnAndroid() = fixture { context, _ ->
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("orbis-creation-cross-runtime/theme.zip").use { it.readBytes() }
        val library = CreationLocalLibrary(context, "owner")
        val prepared = library.prepareFile(bytes)
        val importer = CreationImporter(library); val result = importer.importNew(importer.inspect(prepared))
        val theme = library.themes.snapshot().entries.single { it.id == result.themeId }.draft!!
        val bitmap = BitmapFactory.decodeFile(library.themes.asset(theme.assets.single()).path)
        try { assertEquals(32, bitmap.width); assertEquals(24, bitmap.height); assertTrue(bitmap.hasAlpha()) }
        finally { bitmap.recycle() }
        assertNull(library.themes.snapshot().active)
    }
}
