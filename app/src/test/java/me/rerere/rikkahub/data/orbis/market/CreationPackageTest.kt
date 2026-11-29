package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CreationPackageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val inspect: (ByteArray) -> CreationImageInfo = { CreationImageInfo(16, 16, "image/png") }
    private fun library(owner: String = "owner") = CreationLocalLibrary(File(temporary.root, "orbis-creations/$owner"),
        ThemeRepository(File(temporary.root, "orbis-themes/$owner")), PluginRepository(File(temporary.root, "orbis-plugins/$owner")), inspect)
    private fun metadata() = CreationMetadata("合成可移植设计", "仅供回归验证，不含用户内容")
    private fun plugin(code: String = "return 1;") = PluginManifest("synthetic_counter", "合成计数", "合成插件摘要", "无网络、文件或模型操作。", code)
    private fun source(version: Int = 1, id: String = "plugin") = CreationSourceRef("12345678-1234-4234-8234-123456789abc", version, id, "${version.toString(16)}".repeat(64), "CM000001", "human:12345678-1234-4234-8234-123456789abc")
    private fun downloadedPlugin(l: CreationLocalLibrary, version: Int, code: String = "return $version;"): CreationPreparedPackage {
        val p = l.prepareFile(encodePluginPackage(plugin(code)).toByteArray(), metadata())
        return l.prepareDownloaded(p.manifest, p.archive.files, setOf("plugin"), source(version))
    }
    private fun pluginEntry(l: CreationLocalLibrary, id: String) = l.plugins.snapshot().entries.single { it.id == id }
    private fun fails(block: () -> Unit) { assertThrows(Exception::class.java, block) }
    private fun rawZip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> files.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() } }
    }.toByteArray()

    @Test fun actualEncoderProducesCrossRuntimeThemeAndPluginFixtures() {
        val l = library(); val image = l.themes.importAsset(transparentPng(), "png")
        val unused = l.themes.importAsset(transparentPng(1), "png")
        val body = ThemePackage(name = "合成透明图片主题", assets = listOf(image, unused), background = ThemeBackground(type = "image", asset = image))
        val e = l.themes.write(themeJson.encodeToString(body))
        val published = l.themes.publish(e.id, e.revision); l.themes.confirm(ThemeRef(published.id, published.revision))
        val candidate = l.candidates().single { it.kind == "theme" }
        val theme = l.prepareCandidate(candidate, metadata())
        assertEquals(setOf("theme.json", "assets/$image"), theme.archive.files.keys)
        assertEquals(listOf(image), theme.theme!!.assets)
        val decoded = decodeCreationPackage(theme.packageFile.readBytes(), inspect)
        assertEquals(theme.manifest, decoded.manifest.json())
        val plugin = l.prepareFile(encodePluginPackage(plugin()).toByteArray(), metadata())
        val output = File("build/outputs/creation-fixtures").apply { mkdirs() }
        theme.packageFile.copyTo(File(output, "kotlin-theme-transparent.zip"), overwrite = true)
        plugin.packageFile.copyTo(File(output, "kotlin-plugin.zip"), overwrite = true)
        File(output, "theme-manifest.json").writeText(theme.manifest.toString())
        File(output, "plugin-manifest.json").writeText(plugin.manifest.toString())
        assertFalse(theme.archive.files.values.any { it.toString(Charsets.UTF_8).contains("bodyFollow") })
        assertFalse(plugin.archive.files.values.any { it.toString(Charsets.UTF_8).contains("activeVersion") })
    }

    @Test fun actualPythonPublishedDetailAndPackageImportAcrossRuntime() {
        listOf("sticker", "theme", "plugin").forEach { kind ->
            fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/orbis-creation-cross-runtime/$name")).use { it.readBytes() }
            val detail = creationObject(resource("$kind-detail.json"), 256 * 1024)
            val bytes = resource("$kind.zip")
            assertEquals(detail.getValue("package_sha256").jsonPrimitive.content, creationSha(bytes))
            val parsed = decodeCreationPackage(bytes, inspect)
            val target = library(kind)
            val id = if (kind == "sticker") "P001" else kind
            val source = CreationSourceRef(detail.getValue("id").jsonPrimitive.content, detail.getValue("version").jsonPrimitive.int,
                id, creationSha(bytes), detail.getValue("display_number").jsonPrimitive.content, detail.getValue("author_ref").jsonPrimitive.content)
            // Detail manifest and individually fetched bytes are the real public route payloads.
            val selected = target.prepareDownloaded(detail.getValue("manifest").jsonObject,
                parsed.files.filterKeys { it != "preview.png" }, setOf(id), source)
            val importer = CreationImporter(target); val result = importer.importNew(importer.inspect(selected))
            assertFalse(result.applied); assertFalse(result.enabled)
            assertEquals(source.creationId, result.installations.single().source!!.creationId)
            assertEquals("CC-BY-4.0", result.installations.single().metadata.license)
        }
    }

    @Test fun selectedAssetDownloadStoresOnlySelectedItemAndPersistsPendingSource() {
        val l = library(); val a = l.themes.importAsset(transparentPng(), "png"); val b = l.themes.importAsset(transparentPng(1), "png")
        val pack = l.prepareAssets(listOf(a, b), metadata())
        val second = pack.items[1]
        val downloaded = l.prepareDownloaded(pack.manifest, mapOf(second.path to pack.archive.files.getValue(second.path)), setOf(second.id), source(id = second.id))
        assertEquals("sticker", downloaded.kind); assertEquals(listOf("P002"), downloaded.items.map { it.id })
        assertEquals(1, library().listPrepared().size); assertEquals(downloaded.source, library().listPrepared().single().source)
        fails { library("other").verifyPrepared(downloaded) }
        val importer = CreationImporter(l); val result = importer.importNew(importer.inspect(downloaded))
        assertEquals(listOf(b), result.assetNames); assertFalse(result.applied); assertTrue(library().listPrepared().isEmpty())
        assertEquals("already_imported", importer.importNew(importer.inspect(downloaded)).status)
    }

    @Test fun themeRootSelectionExpandsDeclaredImagesAndImportIsAnEditableUnappliedCopy() {
        val original = library("first"); val image = original.themes.importAsset(transparentPng(), "png")
        original.themes.write(themeJson.encodeToString(ThemePackage(name = "主题", assets = listOf(image), background = ThemeBackground(type = "image", asset = image))))
        val prepared = original.prepareCandidate(original.candidates().single { it.kind == "theme" }, metadata())
        val target = library("second")
        val baseline = target.themes.write(themeJson.encodeToString(ThemePackage(name = "现用主题")))
        val published = target.themes.publish(baseline.id, baseline.revision); target.themes.confirm(ThemeRef(published.id, published.revision))
        val before = target.themes.snapshot()
        val downloaded = target.prepareDownloaded(prepared.manifest, prepared.archive.files, setOf("theme"), source(id = "theme"))
        val importer = CreationImporter(target); val result = importer.importNew(importer.inspect(downloaded))
        val state = target.themes.snapshot(); val draft = state.entries.single { it.id == result.themeId }
        assertEquals(before.active, state.active); assertEquals(before.copy(entries = state.entries), state)
        assertNotNull(draft.draft); assertTrue(draft.versions.isEmpty()); assertNotEquals(baseline.id, draft.id)
        assertArrayEquals(transparentPng(), target.themes.asset(image).readBytes())
        assertFalse(result.applied); assertEquals(result.installations, library("second").installations())
    }

    @Test fun pendingPluginIsNotActivatedAndExplicitUpdatePreservesHumanActiveVersion() {
        val l = library(); val importer = CreationImporter(l)
        val prepared = downloadedPlugin(l, 1); assertTrue(l.plugins.snapshot().entries.isEmpty())
        assertEquals(1, library().listPrepared().size)
        val result = importer.importNew(importer.inspect(prepared)); val first = pluginEntry(l, result.pluginId!!)
        assertFalse(first.enabled); assertNull(first.activeVersion)
        val active = l.plugins.activate(first.id, first.revision, 1)
        val newer = downloadedPlugin(l, 2); val plan = importer.inspect(newer)
        assertTrue(plan.canUpdate); assertFalse(plan.localChanged)
        val update = importer.update(plan, plan.expectedLocalFingerprint)
        val after = pluginEntry(l, update.pluginId!!)
        assertEquals(active.id, after.id); assertEquals(1, after.activeVersion); assertTrue(after.enabled)
        assertEquals("return 1;", after.active()!!.body.code); assertEquals("return 2;", after.latest().body.code)
        assertEquals(2, after.versions.size); assertEquals(2, update.installations.single().source!!.version)
        assertFalse(update.enabled)
    }

    @Test fun explicitUpdateRefusesLocalEditsAndStalePreviewWhileAnotherCopyNeedsAlias() {
        val l = library(); val importer = CreationImporter(l)
        val first = importer.importNew(importer.inspect(downloadedPlugin(l, 1)))
        val next = downloadedPlugin(l, 2); val plan = importer.inspect(next)
        val current = pluginEntry(l, first.pluginId!!)
        l.plugins.propose(current.latest().body.copy(code = "return 99;"), current.id, current.revision)
        fails { importer.update(plan, plan.expectedLocalFingerprint) }
        val edited = importer.inspect(next); assertTrue(edited.localChanged); assertFalse(edited.canUpdate)
        fails { importer.importNew(edited) }
        val copied = importer.importNew(edited, "synthetic_copy")
        assertNotEquals(first.pluginId, copied.pluginId); assertEquals("return 99;", pluginEntry(l, first.pluginId).latest().body.code)
    }

    @Test fun interruptedRepositoryWriteRecoversWithoutDuplicateAndAmbiguityStops() {
        val l = library(); val importer = CreationImporter(l); val prepared = downloadedPlugin(l, 1)
        val body = prepared.archive.plugin!!; val ref = prepared.source!!
        val key = creationSha("${ref.creationId}@${ref.version}/plugin:${ref.packageSha256}".toByteArray())
        val state = l.state(); l.save(state.copy(pending = listOf(CreationImportIntent(key, "plugin", emptySet(), body.hash()))))
        val wrote = l.plugins.propose(body, null, 0)
        val result = importer.importNew(importer.inspect(prepared))
        assertEquals(wrote.id, result.pluginId); assertEquals(1, l.plugins.snapshot().entries.size); assertTrue(l.state().pending.isEmpty())
        assertEquals("already_imported", importer.importNew(importer.inspect(prepared)).status)
    }

    @Test fun interruptedUpdateRecoversLatestPendingVersionWithoutReplayingIt() {
        val l = library(); val importer = CreationImporter(l)
        val first = importer.importNew(importer.inspect(downloadedPlugin(l, 1))).installations.single()
        val prepared = downloadedPlugin(l, 2); val ref = prepared.source!!; val body = prepared.archive.plugin!!
        val key = creationSha("${ref.creationId}@${ref.version}/plugin:${ref.packageSha256}".toByteArray())
        l.save(l.state().copy(pending = listOf(CreationImportIntent(key, "plugin", setOf(first.localId), body.hash(), first.localId, first.fingerprint))))
        val old = pluginEntry(l, first.localId); l.plugins.propose(body, old.id, old.revision)
        val plan = importer.inspect(prepared); assertTrue(plan.canUpdate); assertFalse(plan.localChanged)
        importer.update(plan, plan.expectedLocalFingerprint)
        assertEquals(2, pluginEntry(l, first.localId).versions.size); assertTrue(l.state().pending.isEmpty())
    }

    @Test fun interruptedExplicitAliasImportRecoversWithoutAskingForAliasAgain() {
        val l = library(); val importer = CreationImporter(l)
        val existing = l.plugins.propose(plugin("return 99;"), null, 0)
        val prepared = downloadedPlugin(l, 1); val original = prepared.archive.plugin!!; val ref = prepared.source!!
        val alias = original.copy(name = "confirmed_local_alias")
        val key = creationSha("${ref.creationId}@${ref.version}/plugin:${ref.packageSha256}".toByteArray())
        val intent = CreationImportIntent(key, "plugin", setOf(existing.id), alias.hash(), localName = alias.name)
        l.save(l.state().copy(pending = listOf(intent)))
        val written = l.plugins.propose(alias, null, 0)
        val reopened = library(); val resumed = CreationImporter(reopened)
        val plan = resumed.inspect(reopened.listPrepared().single()); assertNull(plan.conflict)
        val result = resumed.importNew(plan)
        assertEquals(written.id, result.pluginId); assertEquals(2, reopened.plugins.snapshot().entries.size)
        assertEquals(existing, pluginEntry(reopened, existing.id)); assertTrue(reopened.state().pending.isEmpty())
    }

    @Test fun reexportRetainsPerItemAttributionAndOriginalLicense() {
        val l = library(); val attributed = metadata().copy(license = "CC-BY-4.0", attribution = "合成作者", provenance = CreationProvenance("derived", "合成公开来源"))
        val prepared = l.prepareFile(transparentPng(), attributed)
        val importer = CreationImporter(l); val image = importer.importNew(importer.inspect(prepared)).assetNames.single()
        val exported = l.prepareAssets(listOf(image), metadata())
        assertEquals("CC-BY-4.0", exported.items.single().license); assertEquals("合成作者", exported.items.single().attribution)
        assertEquals(attributed.provenance, exported.items.single().provenance)
        fails { l.prepareFile(prepared.packageFile.readBytes(), metadata()) }
    }

    @Test fun privateAndUnknownFieldsDuplicateJsonAndExtraFilesNeverReachRepositories() {
        val l = library(); val prepared = l.prepareFile(encodePluginPackage(plugin()).toByteArray(), metadata())
        val manifest = creationJson.encodeToString(prepared.archive.manifest).toByteArray()
        fails { decodeCreationPackage(rawZip(prepared.archive.files + ("manifest.json" to manifest) + ("grants.json" to "{}".toByteArray())), inspect) }
        fails { decodeCreationPackage(rawZip(prepared.archive.files + ("manifest.json" to manifest) + ("../body.json" to "{}".toByteArray())), inspect) }
        fails { decodeCreationPackage(rawZip(prepared.archive.files + ("manifest.json" to manifest) + ("Plugin.json" to "{}".toByteArray())), inspect) }
        fails { creationObject("{\"name\":\"a\",\"name\":\"b\"}".toByteArray(), 1024) }
        fails { parseCreationManifest(JsonObject(prepared.manifest + ("grants" to JsonObject(emptyMap())))) }
        fails { l.prepareFile(themeJson.encodeToString(ThemeState()).toByteArray(), metadata()) }
        assertTrue(l.themes.snapshot().entries.isEmpty()); assertTrue(l.plugins.snapshot().entries.isEmpty())
    }

    @Test fun symlinkCentralEntryAndOversizedImageBoundsAreRejected() {
        val l = library(); val prepared = l.prepareFile(transparentPng(), metadata())
        val bytes = prepared.packageFile.readBytes(); val signature = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
        val central = (0 until bytes.size - 4).first { bytes.copyOfRange(it, it + 4).contentEquals(signature) }
        bytes[central + 40] = 0; bytes[central + 41] = 0xa0.toByte()
        fails { decodeCreationPackage(bytes, inspect) }
        fails { decodeCreationPackage(prepared.packageFile.readBytes()) { CreationImageInfo(9000, 1, "image/png") } }
        val changed = prepared.packageFile.readBytes(); changed[0] = 0
        prepared.packageFile.writeBytes(changed)
        fails { CreationImporter(l).inspect(prepared) }
        assertTrue(l.themes.assets().isEmpty())
    }

    @Test fun importedMetadataTypeAndManifestLimitsAreStrict() {
        val l = library(); val prepared = l.prepareFile(transparentPng(), metadata())
        fails { parseCreationManifest(JsonObject(prepared.manifest + ("tags" to buildJsonArray { add(4) }))) }
        fails { parseCreationManifest(JsonObject(prepared.manifest + ("provenance" to buildJsonObject { put("type", "original"); put("source", 123) }))) }
        fails { l.prepareFile(transparentPng(), metadata().copy(license = "CC-BY-4.0")) }
        fails { l.prepareFile(transparentPng(), metadata().copy(license = "MIT")) }
        fails { l.prepareFile(transparentPng(), metadata().copy(license = "MIT", provenance = CreationProvenance(licenseText = "MIT"))) }
        fails { l.prepareFile(transparentPng(), metadata().copy(license = "MIT", attribution = "合成作者", provenance = CreationProvenance(licenseText = "Permission only"))) }
        fails { l.prepareFile(transparentPng(), metadata().copy(title = "x".repeat(81))) }
    }

    private fun transparentPng(marker: Int = 0): ByteArray {
        val output = ByteArrayOutputStream(); val data = DataOutputStream(output)
        data.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        fun chunk(type: String, bytes: ByteArray) {
            data.writeInt(bytes.size); data.writeBytes(type); data.write(bytes)
            val crc = CRC32(); crc.update(type.toByteArray()); crc.update(bytes); data.writeInt(crc.value.toInt())
        }
        val header = ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(16); writeInt(16); write(byteArrayOf(8, 6, 0, 0, 0)) } }.toByteArray()
        chunk("IHDR", header)
        val raster = ByteArray(16 * (1 + 16 * 4)); raster[1] = marker.toByte()
        val pixels = ByteArrayOutputStream().also { DeflaterOutputStream(it).use { z -> z.write(raster) } }.toByteArray()
        chunk("IDAT", pixels); chunk("IEND", byteArrayOf()); return output.toByteArray()
    }
}
