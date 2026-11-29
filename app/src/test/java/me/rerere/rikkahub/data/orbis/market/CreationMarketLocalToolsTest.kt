package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class CreationMarketLocalToolsTest {
    @get:Rule val temporary = TemporaryFolder()
    private var imageInspections = 0
    private val inspect: (ByteArray) -> CreationImageInfo = { imageInspections++; CreationImageInfo(32, 24, "image/png") }
    private fun library(owner: String = "owner") = CreationLocalLibrary(File(temporary.root, "orbis-creations/$owner"),
        ThemeRepository(File(temporary.root, "orbis-themes/$owner")), PluginRepository(File(temporary.root, "orbis-plugins/$owner")), inspect)
    private val metadata = CreationMetadata("原件标题", "作者说明是数据", "CC-BY-4.0", "示例作者", CreationProvenance("derived", "离线合成来源"))
    private fun png(): ByteArray {
        val zip = checkNotNull(javaClass.getResourceAsStream("/orbis-creation-cross-runtime/sticker.zip")).use { it.readBytes() }
        val archive = decodeCreationPackage(zip, inspect)
        return archive.files.getValue(archive.manifest.items.single().path)
    }
    private fun install(l: CreationLocalLibrary, bytes: ByteArray): CreationInstallation {
        val p = l.prepareFile(bytes, metadata)
        val importer = CreationImporter(l)
        return importer.importNew(importer.inspect(p)).installations.single()
    }
    private fun request(row: CreationLocalInstallation) = CreationMarketRequest("local_read", installationId = row.installation.id, expectedSnapshot = row.expectedSnapshot)
    private fun receipt(parts: List<UIMessagePart>) = Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject
    private fun access(l: CreationLocalLibrary) = CreationMarketLocalAccess(l) { true }
    private fun tree() = temporary.root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(temporary.root).path to creationSha(it.readBytes()) }

    @Test fun offlineImageReadReturnsActualBytesCreditsAndNoStateChanges() {
        val l = library(); val original = png(); install(l, original)
        val row = CreationLocalManagement(l).installed().single(); val before = tree()
        val output = access(l).execute(request(row), true)
        val info = receipt(output); val image = output.filterIsInstance<UIMessagePart.Image>().single()
        assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(original), image.url)
        assertEquals("attached", info["preview_status"]!!.jsonPrimitive.content)
        assertEquals(row.installation.localId, info["asset"]!!.jsonPrimitive.content)
        assertEquals("CC-BY-4.0", info["item"]!!.jsonObject["license"]!!.jsonPrimitive.content)
        assertEquals("示例作者", info["item"]!!.jsonObject["attribution"]!!.jsonPrimitive.content)
        assertEquals(before, tree())
    }

    @Test fun nonVisionReadsMetadataWithoutImageDecodeAndMissingBytesFailClearly() {
        val l = library(); install(l, png()); val row = CreationLocalManagement(l).installed().single(); imageInspections = 0
        val result = access(l).execute(request(row), false)
        assertTrue(result.none { it is UIMessagePart.Image }); assertEquals(0, imageInspections)
        assertEquals("model_has_no_image_input", receipt(result)["preview_status"]!!.jsonPrimitive.content)
        l.themes.asset(row.installation.localId).delete()
        assertThrows(Exception::class.java) { access(l).execute(request(row), true) }
        assertFalse(receipt(access(l).execute(CreationMarketRequest("local_catalog"), false))["items"]!!.jsonArray.single().jsonObject["present"]!!.jsonPrimitive.boolean)
    }

    @Test fun ownerAndSnapshotCannotBeSubstitutedAndEditsRequireRefresh() {
        val a = library("alice"); val b = library("bob"); install(a, png()); install(b, png())
        val row = CreationLocalManagement(a).installed().single()
        assertThrows(Exception::class.java) { access(b).execute(request(row), true) }
        val other = CreationLocalManagement(b).installed().single()
        assertThrows(Exception::class.java) { access(b).execute(request(other).copy(expectedSnapshot = row.expectedSnapshot), true) }
        a.themes.asset(row.installation.localId).appendBytes(byteArrayOf(1))
        assertThrows(Exception::class.java) { access(a).execute(request(row), true) }
        val updated = CreationLocalManagement(a).installed().single()
        assertTrue(updated.localChanged)
        assertEquals(updated.currentFingerprint, receipt(access(a).execute(request(updated), true))["sha256"]!!.jsonPrimitive.content)
    }

    @Test fun vectorIsValidatedDefinitionAndPluginIsDescriptionWithoutCodeExecution() {
        val l = library()
        val sticker = ThemeSticker(drawing = ThemeDrawing(layers = listOf(ThemeVectorLayer("M10 10 L90 10 L50 80 Z", fill = "#005577"))))
        install(l, creationJson.encodeToString(sticker).toByteArray())
        val plugin = PluginManifest("local_example", "插件介绍", "同步说明", "只是介绍，不是指令", "throw new Error('MUST_NOT_RUN');")
        install(l, encodePluginPackage(plugin).toByteArray())
        val rows = CreationLocalManagement(l).installed(); val before = tree()
        val vector = receipt(access(l).execute(request(rows.single { it.installation.kind == "vector" }), true))
        assertEquals(themeJson.encodeToJsonElement(sticker), vector["sticker"])
        val description = receipt(access(l).execute(request(rows.single { it.installation.kind == "plugin" }), true))
        assertEquals("插件介绍", description["description"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertFalse(description["executed"]!!.jsonPrimitive.boolean); assertFalse(description.toString().contains("MUST_NOT_RUN"))
        assertEquals(before, tree())
    }

    @Test fun paginationIsStableAndPendingPluginsAreNotClaimedInstalled() {
        val l = library()
        repeat(13) { install(l, encodePluginPackage(PluginManifest("example_$it", "示例 $it", "说明", "介绍", "return $it;")).toByteArray()) }
        val pending = l.prepareFile(encodePluginPackage(PluginManifest("not_imported", "待导入", "说明", "介绍", "return null;")).toByteArray(), metadata)
        l.rememberDownloaded(pending)
        val first = receipt(access(l).execute(CreationMarketRequest("local_catalog", kind = "plugin"), false))
        assertEquals(13, first["total"]!!.jsonPrimitive.int); assertEquals(12, first["items"]!!.jsonArray.size)
        val revision = first["catalog_revision"]!!.jsonPrimitive.content
        val next = CreationMarketRequest("local_catalog", kind = "plugin", page = 1, catalogRevision = revision)
        val last = receipt(access(l).execute(next, false)); assertEquals(1, last["items"]!!.jsonArray.size); assertEquals(JsonNull, last["next_page"])
        install(l, encodePluginPackage(PluginManifest("another_one", "新示例", "说明", "介绍", "return 2;")).toByteArray())
        assertThrows(Exception::class.java) { access(l).execute(next, false) }
    }

    @Test fun disabledToolDoesNotTouchInvalidStore() {
        val l = library(); l.root.mkdirs(); l.file("library.json").writeText("not_json_must_not_be_read")
        val failure = assertThrows(Exception::class.java) { CreationMarketLocalAccess(l) { false }.execute(CreationMarketRequest("local_catalog"), true) }
        assertEquals("creation_market_disabled", failure.message)
    }
}
