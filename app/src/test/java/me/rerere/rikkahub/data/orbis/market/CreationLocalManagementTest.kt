package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CreationLocalManagementTest {
    @get:Rule val temporary = TemporaryFolder()
    private val inspect: (ByteArray) -> CreationImageInfo = { CreationImageInfo(32, 24, "image/png") }
    private fun library(owner: String = "owner") = CreationLocalLibrary(File(temporary.root, "orbis-creations/$owner"),
        ThemeRepository(File(temporary.root, "orbis-themes/$owner")), PluginRepository(File(temporary.root, "orbis-plugins/$owner")), inspect)
    private val metadata = CreationMetadata("合成下载", "仅用于本地管理回归", "CC-BY-4.0", "合成作者", CreationProvenance("derived", "合成来源，不含用户内容"))
    private fun png(): ByteArray {
        val zip = checkNotNull(javaClass.getResourceAsStream("/orbis-creation-cross-runtime/sticker.zip")).use { it.readBytes() }
        val archive = decodeCreationPackage(zip, inspect)
        return archive.files.getValue(archive.manifest.items.single().path)
    }
    private fun downloaded(l: CreationLocalLibrary): CreationPreparedPackage = l.rememberDownloaded(l.prepareFile(png(), metadata))
    private fun import(l: CreationLocalLibrary, p: CreationPreparedPackage) = CreationImporter(l).let { it.importNew(it.inspect(p)) }
    private fun fails(block: () -> Unit) { assertThrows(Exception::class.java, block) }

    @Test fun completedDownloadsRemainOfflineWithCreditsAndSinglePackageCanReopen() {
        val l = library(); val p = downloaded(l); val manager = CreationLocalManagement(l)
        val before = manager.downloads().single()
        assertFalse(before.completed); assertTrue(before.available); assertEquals(1, before.itemCount)
        val imported = import(l, p)
        assertTrue(l.listPrepared().isEmpty())
        val reopened = CreationLocalManagement(library()); val after = reopened.downloads().single()
        assertTrue(after.completed); assertEquals(metadata, after.metadata)
        fails { reopened.openDownload(after.id, before.expectedSnapshot) }
        assertEquals(p.sha256, reopened.openDownload(after.id, after.expectedSnapshot).sha256)
        assertEquals(imported.assetNames.single(), reopened.installed().single().installation.localId)
    }

    @Test fun deletingDownloadPreservesImportedAssetAndItsLicense() {
        val l = library(); val p = downloaded(l); val result = import(l, p)
        val manager = CreationLocalManagement(l); val row = manager.downloads().single()
        val deleted = manager.deleteDownload(row.id, row.expectedSnapshot)
        assertTrue(deleted.fileDeleted); assertFalse(deleted.importedContentDeleted)
        assertFalse(p.packageFile.exists()); assertTrue(manager.downloads().isEmpty())
        assertTrue(l.themes.asset(result.assetNames.single()).isFile)
        assertEquals(metadata, manager.installed().single().installation.metadata)
    }

    @Test fun sharedArchiveRemainsUntilLastPurposeReferenceIsRemoved() {
        val l = library(); val local = l.prepareFile(png(), metadata)
        val remote = l.prepareDownloaded(local.manifest, local.archive.files)
        val manager = CreationLocalManagement(l); val row = manager.downloads().single()
        assertEquals(local.packageFile, remote.packageFile)
        assertFalse(manager.deleteDownload(row.id, row.expectedSnapshot).fileDeleted)
        l.verifyPrepared(local); assertEquals(1, l.state().prepared.size)
    }

    @Test fun imageDeletionCannotBypassDraftOrRetainedVersionReferences() {
        val l = library(); val result = import(l, downloaded(l)); val asset = result.assetNames.single()
        val manager = CreationLocalManagement(l); val before = manager.installed().single()
        val e = l.themes.write(themeJson.encodeToString(ThemePackage(name = "合成引用", assets = listOf(asset), background = ThemeBackground(type = "image", asset = asset))))
        fails { manager.deleteInstallation(before.installation.id, before.expectedSnapshot) }
        val draft = manager.installed().single(); assertFalse(draft.canDelete); assertTrue(draft.references.single().endsWith(":draft"))
        assertTrue(draft.deleteReason!!.contains("保留版本")); fails { manager.deleteInstallation(draft.installation.id, draft.expectedSnapshot) }
        val published = l.themes.publish(e.id, e.revision)
        l.themes.write(themeJson.encodeToString(ThemePackage(name = "无图片草稿")), published.id, published.revision)
        val retained = manager.installed().single(); assertFalse(retained.canDelete); assertTrue(retained.references.single().endsWith(":${published.revision}"))
        assertTrue(l.themes.asset(asset).isFile)
    }

    @Test fun removingUnusedImageIsScopedAndKeepsDownloadForReimport() {
        val l = library(); val p = downloaded(l); val result = import(l, p); val manager = CreationLocalManagement(l)
        val other = library("other"); val theirs = import(other, downloaded(other))
        val row = manager.installed().single(); assertTrue(row.canDelete)
        assertTrue(manager.deleteInstallation(row.installation.id, row.expectedSnapshot).importedContentDeleted)
        assertFalse(l.themes.asset(result.assetNames.single()).exists()); assertTrue(manager.installed().isEmpty())
        assertTrue(other.themes.asset(theirs.assetNames.single()).isFile); assertEquals(1, manager.downloads().size)
        assertEquals(result.assetNames, import(l, p).assetNames)
    }

    @Test fun changedBytesRequireFreshSnapshotAndCrossOwnerSnapshotsAreRejected() {
        val l = library(); val p = downloaded(l); val result = import(l, p); val manager = CreationLocalManagement(l)
        val row = manager.installed().single()
        l.themes.asset(result.assetNames.single()).appendBytes(byteArrayOf(1))
        fails { manager.deleteInstallation(row.installation.id, row.expectedSnapshot) }
        val fresh = manager.installed().single(); assertTrue(fresh.localChanged); assertTrue(fresh.canDelete)
        val other = library("other"); import(other, downloaded(other))
        val theirs = CreationLocalManagement(other).installed().single()
        fails { CreationLocalManagement(other).deleteInstallation(theirs.installation.id, fresh.expectedSnapshot) }
        manager.deleteInstallation(fresh.installation.id, fresh.expectedSnapshot)
        assertTrue(other.themes.asset(result.assetNames.single()).isFile)
    }

    @Test fun vectorCanBeReadByAiAndRemovalDoesNotModifyCopiedTheme() {
        val l = library(); val sticker = ThemeSticker(drawing = ThemeDrawing(layers = listOf(ThemeVectorLayer("M10 10 L90 10 L50 80 Z", fill = "#005577"))))
        val p = l.rememberDownloaded(l.prepareFile(creationJson.encodeToString(sticker).toByteArray(), metadata)); import(l, p)
        val body = ThemePackage(name = "已复制矢量", bubbles = ThemeBubbles(assistant = ThemeBubble(stickers = listOf(sticker))))
        l.themes.write(themeJson.encodeToString(body)); val before = l.themes.snapshot()
        val manager = CreationLocalManagement(l); val row = manager.installed().single()
        assertEquals(sticker, manager.vectorDefinition(row.installation.id, row.expectedSnapshot))
        assertTrue(manager.deleteInstallation(row.installation.id, row.expectedSnapshot).fileDeleted)
        assertEquals(before, l.themes.snapshot()); assertTrue(p.packageFile.exists())
    }

    @Test fun themesAndPluginsRedirectToTheirExistingManagementWithoutDeleting() {
        val l = library()
        val theme = l.rememberDownloaded(l.prepareFile(themeJson.encodeToString(ThemePackage(name = "合成主题")).toByteArray(), metadata))
        val themeId = import(l, theme).themeId!!
        val plugin = PluginManifest("synthetic_local", "合成插件", "管理回归", "无操作", "return 1;")
        val packageFile = l.rememberDownloaded(l.prepareFile(encodePluginPackage(plugin).toByteArray(), metadata))
        val pluginId = import(l, packageFile).pluginId!!
        val entry = l.plugins.snapshot().entries.single(); l.plugins.activate(entry.id, entry.revision, 1)
        val manager = CreationLocalManagement(l); val rows = manager.installed()
        assertEquals(setOf("manage_theme", "manage_plugin"), rows.map { it.deleteAction }.toSet())
        rows.forEach { assertFalse(it.canDelete); fails { manager.deleteInstallation(it.installation.id, it.expectedSnapshot) } }
        assertEquals(themeId, l.themes.snapshot().entries.single().id)
        assertEquals(pluginId, l.plugins.snapshot().entries.single().id); assertTrue(l.plugins.snapshot().entries.single().enabled)
    }

    @Test fun legacyRecordsAndMissingDownloadedFilesStayVisibleAndRemovable() {
        val l = library(); val p = downloaded(l); val state = l.state()
        l.save(state.copy(prepared = state.prepared.map { it.copy(metadata = null, kind = null, itemCount = 0) }))
        val manager = CreationLocalManagement(library()); val legacy = manager.downloads().single()
        assertEquals(metadata, legacy.metadata); assertTrue(legacy.available)
        p.packageFile.delete()
        val missing = manager.downloads().single(); assertFalse(missing.available); assertEquals("creation_prepared_missing", missing.error)
        fails { manager.deleteDownload(missing.id, legacy.expectedSnapshot) }
        assertFalse(manager.deleteDownload(missing.id, missing.expectedSnapshot).fileDeleted)
        assertTrue(manager.downloads().isEmpty())
    }

    @Test fun newImportIntentBlocksDeletionUntilRecoveryCompletes() {
        val l = library(); val p = downloaded(l); import(l, p); val manager = CreationLocalManagement(l)
        val download = manager.downloads().single(); val item = manager.installed().single()
        l.save(l.state().copy(pending = listOf(CreationImportIntent("synthetic", "image", emptySet(), item.installation.fingerprint))))
        fails { manager.deleteDownload(download.id, download.expectedSnapshot) }
        fails { manager.deleteInstallation(item.installation.id, item.expectedSnapshot) }
        assertTrue(p.packageFile.exists()); assertTrue(l.themes.asset(item.installation.localId).isFile)
    }

    @Test fun repeatOfficialStyleDownloadReusesOneCompletedRecordWithoutMergingDifferentSources() {
        val l = library(); val first = downloaded(l); import(l, first)
        val repeated = downloaded(l)
        assertEquals(first.localDraftId, repeated.localDraftId)
        assertEquals("already_imported", import(l, repeated).status)
        assertEquals(1, l.state().prepared.size)
        assertTrue(CreationLocalManagement(l).downloads().single().completed)
        val source1 = CreationSourceRef("12345678-1234-4234-8234-123456789abc", 1, "P001", "a".repeat(64))
        val source2 = source1.copy(version = 2, packageSha256 = "b".repeat(64))
        l.rememberDownloaded(l.prepareFile(png(), metadata), source1)
        l.rememberDownloaded(l.prepareFile(png(), metadata), source2)
        val records = CreationLocalManagement(l).downloads()
        assertEquals(3, records.size); assertEquals(setOf(null, source1, source2), records.map { it.source }.toSet())
        assertTrue(records.all { it.metadata == metadata })
    }

    @Test fun distinctSourcesSharingImageOrVectorKeepBytesUntilTheirLastLocalRecordIsRemoved() {
        listOf("image", "vector").forEach { kind ->
            val l = library(kind)
            val sticker = ThemeSticker(drawing = ThemeDrawing(layers = listOf(ThemeVectorLayer("M0 0 L10 10", stroke = "#445566"))))
            val raw = if (kind == "image") png() else creationJson.encodeToString(sticker).toByteArray()
            val source1 = CreationSourceRef("12345678-1234-4234-8234-123456789abc", 1, "P001", "a".repeat(64))
            val source2 = source1.copy(creationId = "22345678-1234-4234-8234-123456789abc")
            val a = l.rememberDownloaded(l.prepareFile(raw, metadata), source1)
            val b = l.rememberDownloaded(l.prepareFile(raw, metadata), source2)
            val first = import(l, a).installations.single(); val second = import(l, b).installations.single()
            assertNotEquals(first.id, second.id); assertEquals(first.localId, second.localId)
            val referenced = if (kind == "image") l.themes.write(themeJson.encodeToString(ThemePackage(name = "保留图片引用", assets = listOf(first.localId),
                background = ThemeBackground(type = "image", asset = first.localId)))) else null
            val manager = CreationLocalManagement(l); val selected = manager.installed().single { it.installation.id == first.id }
            assertEquals(1, selected.sharedRecordCount); assertTrue(selected.canDelete)
            val result = manager.deleteInstallation(first.id, selected.expectedSnapshot)
            assertEquals("local_record_removed_shared", result.status); assertFalse(result.fileDeleted)
            val remaining = manager.installed().single(); assertTrue(remaining.present); assertFalse(remaining.localChanged)
            assertEquals(second.id, remaining.installation.id); assertEquals(source2, remaining.installation.source)
            if (referenced != null) {
                assertFalse(remaining.canDelete)
                fails { manager.deleteInstallation(second.id, remaining.expectedSnapshot) }
                l.themes.delete(referenced.id, referenced.revision)
            }
            val last = manager.installed().single()
            assertTrue(manager.deleteInstallation(second.id, last.expectedSnapshot).fileDeleted)
            assertTrue(manager.installed().isEmpty()); assertEquals(2, manager.downloads().size)
        }
    }
}
