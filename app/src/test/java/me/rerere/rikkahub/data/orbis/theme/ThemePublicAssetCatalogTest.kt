package me.rerere.rikkahub.data.orbis.theme

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ThemePublicAssetCatalogTest {
    @Test fun bundledCatalogValidatesAndEveryNumberMapsToExactlyOneUnchangedPublicSource() {
        val catalog = parseThemePublicAssetCatalog(File("src/main/assets/$THEME_PUBLIC_CATALOG_ASSET").readText())
        assertEquals(79, catalog.items.size); assertEquals(74, catalog.items.count { it.kind == "image" })
        assertEquals(5, catalog.items.count { it.kind == "vector" }); assertEquals(4, catalog.pages.size)
        catalog.items.forEach { item ->
            assertEquals(item, catalog.item(item.displayNumber, catalog.version))
            assertEquals(item, catalog.item(item.assetId, catalog.version))
            assertTrue(item.sourceUrl.contains("/$THEME_PUBLIC_ASSET_SOURCE_REVISION/"))
        }
        catalog.pages.forEach { assertTrue(catalog.sheet(it).url.contains("/$THEME_PUBLIC_CATALOG_REVISION/")) }
    }

    @Test fun invalidPagesVersionsNumbersAndRemoteSourcesFailBeforeAnyFetch() = runBlocking {
        val fixture = fixture(); var fetches = 0
        val tool = service(fixture, fetch = { fetches++; error("not_expected") })
        for (raw in listOf("""{"action":"assets_catalog","page":-1}""", """{"action":"assets_catalog","page":1}""",
            """{"action":"assets_catalog","page":"0"}""", """{"action":"assets_catalog","url":"https://example.org"}""",
            """{"action":"assets_download","asset_id":"SB001","catalog_version":"old"}""",
            """{"action":"assets_download","asset_id":"../secret","catalog_version":"synthetic-v1"}""")) {
            assertTrue(runCatching { tool.execute(Json.parseToJsonElement(raw).jsonObject) }.isFailure)
        }
        assertEquals(0, fetches)
        val changed = fixture.catalog.items.first().copy(sourceUrl = "https://example.org/image.png")
        assertTrue(runCatching { fixture.catalog.copy(items = listOf(changed, fixture.catalog.items.last())).validate() }.isFailure)
        assertTrue(runCatching { fixture.catalog.copy(items = listOf(changed.copy(sourceUrl = fixture.catalog.items.first().sourceUrl,
            displayNumber = "SB002"), fixture.catalog.items.last())).validate() }.isFailure)
        assertTrue(runCatching { themePublicAssetUrl(THEME_PUBLIC_ASSET_SOURCE_REVISION, "$THEME_PUBLIC_ASSET_ROOT/../secret") }.isFailure)
    }

    @Test fun catalogFetchesOnlyOneSheetAndNonVisionReceivesAnHonestMetadataOnlyResult() = runBlocking {
        val fixture = fixture(); val fetched = mutableListOf<String>(); var imports = 0
        val tool = service(fixture, fetch = { fetched += it.url; fixture.sheet }, importImage = { _, _ -> imports++; "unexpected" })
        val result = tool.execute(args("assets_catalog"))
        assertEquals(listOf(fixture.catalog.sheet(fixture.catalog.pages.single()).url), fetched)
        assertEquals(1, result.filterIsInstance<UIMessagePart.Image>().size); assertEquals(0, imports)
        assertEquals(0, receipt(result)["original_assets_downloaded"]!!.jsonPrimitive.int)
        val nonVision = service(fixture, vision = false, fetch = { error("no_network_without_image_input") })
            .execute(args("assets_catalog"))
        assertFalse(nonVision.any { it is UIMessagePart.Image })
        assertEquals("model_has_no_image_input", receipt(nonVision)["preview_status"]!!.jsonPrimitive.content)
        assertTrue(nonVision.filterIsInstance<UIMessagePart.Text>().last().text.contains("没有看到缩略图"))
    }

    @Test fun exactNumberFetchesOnlySelectedImageOrValidatedVectorWithoutApplyingATheme() = runBlocking {
        val fixture = fixture(); val fetched = mutableListOf<String>(); var imports = 0
        val tool = service(fixture, fetch = { file ->
            fetched += file.url; if (file.mediaType == "application/json") fixture.vector else fixture.image
        }, importImage = { item, bytes -> imports++; assertArrayEquals(fixture.image, bytes); "${item.sha256}.png" })
        val image = receipt(tool.execute(args("assets_download", "SB001")))
        assertEquals("asset_imported", image["status"]!!.jsonPrimitive.content)
        assertEquals("${fixture.catalog.items.first().sha256}.png", image["asset"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), image["theme_changed"])
        val vector = receipt(tool.execute(args("assets_download", fixture.catalog.items.last().assetId)))
        assertEquals("downloaded_not_imported", vector["status"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), vector["imported"])
        assertEquals(Json.parseToJsonElement(fixture.vector.toString(Charsets.UTF_8)), vector["definition"])
        assertEquals(1, imports); assertEquals(fixture.catalog.items.map { it.sourceUrl }, fetched)
        assertTrue(fetched.none { "contact-sheet" in it })
    }

    @Test fun corruptBytesOrInvalidVectorNeverReachTheImporterOrFetchAnyFallback() = runBlocking {
        val fixture = fixture(); var fetches = 0; var imports = 0
        for (data in listOf(byteArrayOf(1), byteArrayOf(9, 9, 9))) {
            val tool = service(fixture, fetch = { fetches++; data }, importImage = { _, _ -> imports++; "bad" })
            assertTrue(runCatching { tool.execute(args("assets_download", "SB001")) }.isFailure)
        }
        val bad = fixture("""{"anchor":"topStart","size":32,"drawing":{"layers":[{"path":"RUN arbitrary code","stroke":"#778899"}]}}""")
        val tool = service(bad, fetch = { fetches++; bad.vector }, importImage = { _, _ -> imports++; "bad" })
        assertTrue(runCatching { tool.execute(args("assets_download", "SB002")) }.isFailure)
        assertEquals(3, fetches); assertEquals(0, imports)
    }

    @Test fun existingThemeApprovalAndLiveEnableChecksStillProtectDownloads() = runBlocking {
        val fixture = fixture(); var enabled = true; var imports = 0
        val service = service(fixture, enabled = { enabled }, fetch = { enabled = false; fixture.image },
            importImage = { _, _ -> imports++; "bad" })
        val tool = themeTool({ error("no_theme_access_expected") }, { enabled }, publicAssets = service::execute)
        assertFalse(tool.needsApproval(args("assets_catalog")))
        assertTrue(tool.needsApproval(args("assets_download", "SB001")))
        assertEquals("theme-data-v1", tool.hostApproval!!.revision)
        assertEquals(JsonPrimitive(false), receipt(tool.execute(args("assets_download", "SB001")))["ok"])
        assertEquals(0, imports)
    }

    @Test fun httpRejectsRedirectOversizeAndHashMismatchWithoutFollowingAnotherUrl() = runBlocking {
        val fixture = fixture(); val file = fixture.catalog.items.first().file()
        var requests = 0
        fun client(code: Int, bytes: ByteArray, unknownLength: Boolean = false) = OkHttpClient.Builder().addInterceptor { chain ->
            requests++; assertEquals(file.url, chain.request().url.toString())
            assertNull(chain.request().header("Authorization")); assertNull(chain.request().header("Cookie"))
            val body = if (!unknownLength) bytes.toResponseBody() else object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = Buffer().write(bytes)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
                .header("Location", "https://example.org/full-pack.zip").body(body).build()
        }.build()
        assertTrue(runCatching { fetchThemePublicAssetFile(file, client(302, fixture.image)) }.isFailure)
        assertTrue(runCatching { fetchThemePublicAssetFile(file, client(200, fixture.image + byteArrayOf(0))) }.isFailure)
        assertTrue(runCatching { fetchThemePublicAssetFile(file, client(200, fixture.image + byteArrayOf(0), true)) }.isFailure)
        assertTrue(runCatching { fetchThemePublicAssetFile(file, client(200, byteArrayOf(9, 9, 9))) }.isFailure)
        assertArrayEquals(fixture.image, fetchThemePublicAssetFile(file, client(200, fixture.image)))
        assertEquals(5, requests)
        val production = themePublicAssetHttpClient()
        assertFalse(production.followRedirects); assertFalse(production.followSslRedirects)
        assertFalse(production.retryOnConnectionFailure)
    }

    @Test fun optionalLocalPersistenceReceivesExactlyTheFetchedImageAndVectorWithoutDoubleImport() = runBlocking {
        val fixture = fixture(); val fetched = mutableListOf<String>(); val persisted = mutableListOf<String>()
        val tool = service(fixture, fetch = { file ->
            fetched += file.url; if (file.mediaType == "application/json") fixture.vector else fixture.image
        }, importImage = { _, _ -> error("legacy_importer_must_not_run_twice") }, persistDownloaded = { item, bytes ->
            persisted += item.displayNumber
            assertArrayEquals(if (item.kind == "image") fixture.image else fixture.vector, bytes)
            if (item.kind == "image") "${item.sha256}.png" else null
        })
        val image = receipt(tool.execute(args("assets_download", "SB001")))
        val vector = receipt(tool.execute(args("assets_download", "SB002")))
        assertEquals(listOf("SB001", "SB002"), persisted)
        assertEquals(fixture.catalog.items.map { it.sourceUrl }, fetched)
        assertEquals(JsonPrimitive(true), image["saved_locally"])
        assertEquals("${fixture.catalog.items.first().sha256}.png", image["asset"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), vector["saved_locally"])
        assertEquals(JsonPrimitive(false), vector["imported"])
        assertEquals(Json.parseToJsonElement(fixture.vector.toString(Charsets.UTF_8)), vector["definition"])
        assertEquals(JsonPrimitive(false), vector["theme_changed"])
    }

    @Test fun corruptVectorAndPermissionRevocationDoNotPersistLocalDownloads() = runBlocking {
        var persisted = 0
        val invalid = fixture("""{"drawing":{"layers":[{"path":"not a drawing","stroke":"#778899"}]}}""")
        assertTrue(runCatching { service(invalid, fetch = { invalid.vector }, persistDownloaded = { _, _ -> persisted++; null })
            .execute(args("assets_download", "SB002")) }.isFailure)
        val fixture = fixture(); var enabled = true
        assertTrue(runCatching { service(fixture, enabled = { enabled }, fetch = { enabled = false; fixture.image },
            persistDownloaded = { _, _ -> persisted++; "unexpected" }).execute(args("assets_download", "SB001")) }.isFailure)
        assertEquals(0, persisted)
    }

    @Test fun cancellationAfterFetchCannotWriteTheLocalLedger() = runBlocking {
        val fixture = fixture(); var persisted = 0; val job = Job()
        val cancelled = runCatching { withContext(job) {
            service(fixture, fetch = { currentCoroutineContext().cancel(); fixture.image },
                persistDownloaded = { _, _ -> persisted++; "unexpected" }).execute(args("assets_download", "SB001"))
        } }
        assertTrue(cancelled.isFailure); assertEquals(0, persisted)
    }

    private data class Fixture(val catalog: ThemePublicAssetCatalog, val image: ByteArray, val vector: ByteArray, val sheet: ByteArray)
    private fun fixture(vectorText: String = """{"anchor":"topStart","size":32,"drawing":{"layers":[{"path":"M0 0 L10 10","stroke":"#778899"}]}}"""): Fixture {
        val image = byteArrayOf(1, 2, 3); val vector = vectorText.toByteArray(); val sheet = byteArrayOf(4, 5)
        fun item(number: Int, path: String, bytes: ByteArray, kind: String) = ThemePublicAssetItem(
            "SB00$number", number, path, path.substringAfter('/'), "synthetic", "合成素材", if (kind == "image") "paper" else "vector",
            kind, 0, "$THEME_PUBLIC_ASSET_ROOT/$path", themePublicAssetUrl(THEME_PUBLIC_ASSET_SOURCE_REVISION, "$THEME_PUBLIC_ASSET_ROOT/$path"),
            themeCatalogSha256(bytes), bytes.size.toLong(), if (kind == "image") "image/png" else "application/json",
            if (kind == "image") 1 else null, if (kind == "image") 1 else null, if (kind == "image") "CC0-1.0" else "MIT")
        val items = listOf(item(1, "png/synthetic.png", image, "image"), item(2, "vectors/synthetic-sticker.json", vector, "vector"))
        val page = ThemePublicAssetPage(0, "$THEME_PUBLIC_ASSET_ROOT/numbered/pages/contact-sheet-00.jpg", themeCatalogSha256(sheet),
            sheet.size.toLong(), "image/jpeg", 1, 1, 2, items.map { it.displayNumber })
        return Fixture(ThemePublicAssetCatalog(1, "synthetic-v1", THEME_PUBLIC_ASSET_SOURCE_REVISION, THEME_PUBLIC_ASSET_REPOSITORY,
            THEME_PUBLIC_ASSET_ROOT, 0, 24, 1, 2, listOf(page), items), image, vector, sheet)
    }
    private fun service(fixture: Fixture, vision: Boolean = true, enabled: () -> Boolean = { true },
        fetch: suspend (ThemePublicAssetFile) -> ByteArray,
        importImage: suspend (ThemePublicAssetItem, ByteArray) -> String = { _, _ -> error("no_import_expected") },
        persistDownloaded: (suspend (ThemePublicAssetItem, ByteArray) -> String?)? = null) =
        ThemePublicAssetTool(fixture.catalog, THEME_PUBLIC_CATALOG_REVISION, enabled, vision, fetch,
            { _, _ -> "file:///synthetic-public-page.jpg" }, importImage, persistDownloaded)
    private fun args(action: String, id: String? = null) = buildJsonObject {
        put("action", action)
        if (id != null) { put("asset_id", id); put("catalog_version", "synthetic-v1") }
    }
    private fun receipt(parts: List<UIMessagePart>) = Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject
}
