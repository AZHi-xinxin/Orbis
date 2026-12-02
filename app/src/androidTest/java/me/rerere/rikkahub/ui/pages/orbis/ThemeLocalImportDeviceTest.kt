package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ThemeLocalImportDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun bundledGuideExportsExactPublicAssetBytes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = context.assets.open(THEME_AUTHORING_KIT_ASSET).use { it.readBytes() }
        val output = ByteArrayOutputStream()
        context.assets.open(THEME_AUTHORING_KIT_ASSET).use { exportThemeAuthoringKit(it, output) }
        assertArrayEquals(original, output.toByteArray())
        assertTrue(output.size() > 0)
        val names = mutableListOf<String>()
        java.util.zip.ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; names += entry.name; zip.closeEntry() }
        }
        assertTrue(names.any { it.endsWith("给AI的Orbis主题制作与导入指南.txt") })
        assertFalse(names.any { it.contains("409排查") || it.contains("preferences_pb") || it.endsWith("/themes.json") || it == "themes.json" })
    }

    @Test fun actualPngZipSavesPersistentAssetsAndAppliesOnlyAfterExplicitAction() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "theme-local-${UUID.randomUUID()}").canonicalFile
        fun library(owner: String) = CreationLocalLibrary(File(root, "orbis-creations/$owner"),
            ThemeRepository(File(root, "orbis-themes/$owner")), PluginRepository(File(root, "orbis-plugins/$owner")))
        try {
            val source = library("source")
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            bitmap.recycle()
            val image = source.themes.importAsset(png, "png")
            source.themes.write(themeJson.encodeToString(ThemePackage(name = "原生带图测试", assets = listOf(image), background = ThemeBackground("image", image))))
            val bytes = source.prepareCandidate(source.candidates().single { it.kind == "theme" }, CreationMetadata("原生带图测试", "公开合成测试")).packageFile.readBytes()
            val parsed = parseLocalThemeFile(bytes) as LocalThemeFile.Design
            val target = library("target")
            val session = LocalThemeDesignImport(parsed, target.themes) { target }
            assertArrayEquals(png, localThemePreviewAssets(parsed, target.themes).getValue(image))
            assertNull(target.themes.snapshot().active)
            val id = session.save()
            assertNull(target.themes.snapshot().active)
            root.resolve("orbis-themes/source").deleteRecursively()
            root.resolve("orbis-creations/source").deleteRecursively()
            assertArrayEquals(png, library("target").themes.asset(image).readBytes())
            assertEquals(id, session.save())
            session.apply()
            assertEquals(parsed.body, library("target").themes.snapshot().resolve())
            assertFalse(target.themes.snapshot().allowAiApply)
            assertEquals(ThemeState(), library("other").themes.snapshot())
        } finally { root.deleteRecursively() }
    }

    @Test fun smallLargeFontPreviewHasReachableSaveApplyAndCancelDoesNotCommit() {
        var saves = 0; var applies = 0; var cancels = 0; var exports = 0
        val reviewed = LocalThemeFile.Palette(me.rerere.rikkahub.ui.theme.CustomTheme(name = "小屏预览"))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalSettings provides Settings(), LocalDensity provides Density(density.density, 1.6f)) {
                MaterialTheme {
                    ThemeLocalImportContent(text = "", onText = {}, reviewed = reviewed, ownerLabel = "测试助手",
                        busy = false, saved = false, applied = false, error = null,
                        onFile = {}, onInspect = {}, onSave = { if (it) applies++ else saves++ }, onDismiss = { cancels++ },
                        modifier = Modifier.requiredSize(320.dp, 420.dp), onExport = { exports++ })
                }
            }
        }
        compose.onNodeWithTag("theme-local-export-guide").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, exports); assertEquals(0, saves); assertEquals(0, applies) }
        compose.onNodeWithTag("theme-local-close").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, cancels); assertEquals(0, saves); assertEquals(0, applies) }
        compose.onNodeWithTag("theme-local-save").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("theme-local-apply").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, saves); assertEquals(1, applies) }
    }
}
