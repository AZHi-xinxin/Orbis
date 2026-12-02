package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.ui.theme.CustomTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ThemeLocalImportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val inspect: (ByteArray) -> CreationImageInfo = { CreationImageInfo(16, 16, "image/png") }
    private fun themes(owner: String) = ThemeRepository(File(temporary.root, "orbis-themes/$owner")) { Long.MAX_VALUE }
    private fun library(owner: String) = CreationLocalLibrary(File(temporary.root, "orbis-creations/$owner"),
        themes(owner), PluginRepository(File(temporary.root, "orbis-plugins/$owner")), inspect)
    private fun packageBytes(): ByteArray {
        val l = library("source")
        val image = l.themes.importAsset(byteArrayOf(1, 2, 3, 4), "png")
        l.themes.write(themeJson.encodeToString(ThemePackage(name = "合成带图主题", assets = listOf(image),
            background = ThemeBackground("image", image))))
        return l.prepareCandidate(l.candidates().single { it.kind == "theme" },
            CreationMetadata("合成带图主题", "仅测试数据")).packageFile.readBytes()
    }

    @Test fun paletteExportKeepsColorsButCannotReplaceTheSuppliedId() {
        val old = CustomTheme(id = "existing", name = "旧色盘", primaryColorArgb = 0xff406070,
            secondaryColorArgb = 0xff804020, tertiaryColorArgb = 0xff556677)
        val imported = parseLocalThemeFile(themeJson.encodeToString(old).toByteArray()) as LocalThemeFile.Palette
        assertNotEquals(old.id, imported.theme.id)
        assertEquals(old.copy(id = imported.theme.id), imported.theme)
    }

    @Test fun designCannotSilentlyFallBackToPaletteAndMixedOrUnknownFieldsFail() {
        val input = parseLocalThemeFile("""{"schemaVersion":1,"name":"自由曲线","bubbles":{"assistant":{"shape":"ticket"}}}""".toByteArray())
        assertTrue(input is LocalThemeFile.Design)
        assertEquals("ticket", (input as LocalThemeFile.Design).body.bubbles.assistant.shape)
        listOf("""{"name":"混合","primaryColorArgb":4282400832,"bubbles":{}}""",
            """{"name":"未知","css":"body{}"}""", """{"name":"错误","primary":"#112233"}""",
            """{"schemaVersion":1,"name":"未知","html":"<script/>"}""").forEach { raw ->
            assertThrows(Exception::class.java) { parseLocalThemeFile(raw.toByteArray()) }
        }
    }

    @Test fun paletteValidationRejectsInvalidColorsAndExecutableOrMalformedContext() {
        listOf("""{"name":"错色","primaryColorArgb":4294967296}""",
            """{"name":"坏外框","contextFrameJson":"{\"script\":\"alert(1)\"}"}""",
            """{"name":"坏数值","primaryColorArgb":"#112233"}""").forEach {
            assertThrows(Exception::class.java) { parseLocalThemeFile(it.toByteArray()) }
        }
    }

    @Test fun previewAndCancelDoNotCreateThemeOrLibraryState() {
        val parsed = parseLocalThemeFile(packageBytes(), inspect) as LocalThemeFile.Design
        val target = themes("preview")
        assertEquals(1, localThemePreviewAssets(parsed, target).size)
        LocalThemeDesignImport(parsed, target) { error("preview must not open a library") }
        assertEquals(ThemeState(), target.snapshot())
        assertFalse(File(temporary.root, "orbis-themes/preview").exists())
        assertFalse(File(temporary.root, "orbis-creations/preview").exists())
    }

    @Test fun zipSaveReopenApplyPreservesOldThemeOtherOwnerAndHumanPermissions() {
        val raw = packageBytes()
        val parsed = parseLocalThemeFile(raw, inspect) as LocalThemeFile.Design
        val target = themes("target")
        val oldDraft = target.write("""{"name":"原设计"}""")
        val oldVersion = target.publish(oldDraft.id, oldDraft.revision)
        val oldRef = ThemeRef(oldVersion.id, oldVersion.revision)
        target.confirm(oldRef)
        val before = target.snapshot()
        val other = themes("other").snapshot()
        val session = LocalThemeDesignImport(parsed, target) { library("target") }
        val id = session.save()
        assertEquals(id, session.save())
        assertEquals(oldRef, target.snapshot().active)
        assertEquals(before.entries, target.snapshot().entries.filterNot { it.id == id })
        assertEquals(before.allowAiApply, target.snapshot().allowAiApply)
        assertEquals(before.autoApply, target.snapshot().autoApply)
        assertEquals(before.allowMoodEffects, target.snapshot().allowMoodEffects)
        val reopened = themes("target")
        assertEquals(parsed.body, reopened.snapshot().entries.single { it.id == id }.draft)
        parsed.body.assets.forEach { name -> assertArrayEquals(parsed.archive!!.files.getValue("assets/$name"), reopened.asset(name).readBytes()) }
        val importedAgain = LocalThemeDesignImport(parseLocalThemeFile(raw, inspect) as LocalThemeFile.Design, reopened) { library("target") }
        assertEquals(id, importedAgain.save())
        val ref = importedAgain.apply()
        assertEquals(ref, themes("target").snapshot().active)
        assertEquals(parsed.body, themes("target").snapshot().resolve())
        target.revert(); assertEquals(oldRef, target.snapshot().active)
        assertEquals(other, themes("other").snapshot())
    }

    @Test fun plainJsonMissingImageCannotBorrowAnotherOwnerOrWriteADraft() {
        val name = themes("other").importAsset(byteArrayOf(9, 8), "png")
        val body = ThemePackage(name = "未带图片", assets = listOf(name), background = ThemeBackground("image", name))
        val parsed = parseLocalThemeFile(themeJson.encodeToString(body).toByteArray()) as LocalThemeFile.Design
        val session = LocalThemeDesignImport(parsed, themes("target")) { library("target") }
        assertThrows(ThemeAssetException::class.java) { session.save() }
        assertEquals(ThemeState(), themes("target").snapshot())
        assertTrue(themes("other").asset(name).isFile)
    }

    @Test fun applyCannotPublishNewerEditsInsteadOfTheReviewedDesign() {
        val parsed = parseLocalThemeFile("""{"schemaVersion":1,"name":"原预览"}""".toByteArray()) as LocalThemeFile.Design
        val target = themes("owner")
        val session = LocalThemeDesignImport(parsed, target) { error("plain JSON does not need publication metadata") }
        val id = session.save()
        val original = target.snapshot().entries.single()
        target.patch("""{"name":"后来编辑"}""", id, original.revision)
        val latest = target.snapshot()
        assertThrows(IllegalStateException::class.java) { session.apply() }
        assertEquals(latest, target.snapshot())
        assertNull(latest.active)
    }

    @Test fun paletteSaveUsesLatestSettingsAndDoesNotGrantOrReplaceAnyAssistant() {
        val old = CustomTheme(id = "prior", name = "原色盘")
        val latest = Settings(customThemes = listOf(old), themeId = old.id, titlePrompt = "刚修改的标题提示")
        val palette = (parseLocalThemeFile("""{"name":"导入色盘","primaryColorArgb":4282400832}""".toByteArray()) as LocalThemeFile.Palette).theme
        val saved = latest.withImportedPalette(palette, false)
        assertEquals(latest.copy(customThemes = listOf(old, palette)), saved)
        assertEquals(saved, saved.withImportedPalette(palette, false))
        assertEquals(saved.copy(themeId = palette.id), saved.withImportedPalette(palette, true))
        assertThrows(IllegalStateException::class.java) { latest.copy(init = true).withImportedPalette(palette, false) }
    }

    @Test fun assetPackIsNotAcceptedAsAThemeAndCorruptZipDoesNotWrite() {
        val l = library("images")
        val image = l.themes.importAsset(byteArrayOf(3, 1, 4), "png")
        val bytes = l.prepareAssets(listOf(image), CreationMetadata("单图", "不能冒充主题")).packageFile.readBytes()
        val error = assertThrows(IllegalArgumentException::class.java) { parseLocalThemeFile(bytes, inspect) }
        assertEquals("theme_import_not_theme_package", error.message)
        assertThrows(Exception::class.java) { parseLocalThemeFile(byteArrayOf(0x50, 0x4b, 1, 2), inspect) }
        assertFalse(File(temporary.root, "orbis-themes/target").exists())
    }
}
