package me.rerere.rikkahub.data.orbis.market

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class CreationMarketToolsTest {
    private val id = "00000000-0000-4000-8000-000000000001"
    private fun args(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun receipt(parts: List<UIMessagePart>) = args((parts.first() as UIMessagePart.Text).text)
    private val sheet = buildJsonObject { put("path", "/creations/catalogs/test/pages/0") }
    private fun fixture(enabled: () -> Boolean = { true }, vision: Boolean = true,
        read: suspend (CreationMarketRequest) -> JsonObject = { buildJsonObject { put("overview", sheet) } },
        image: suspend (JsonObject) -> String = { "file:///synthetic/preview.png" },
        download: suspend (CreationMarketRequest) -> JsonObject = { error("unexpected_download") },
        local: suspend (CreationMarketRequest, Boolean) -> List<UIMessagePart> = { _, _ -> error("unexpected_local") }
    ) = CreationMarketToolAccess(enabled, vision, read, image, download, local)

    @Test fun invalidOrAmbiguousSelectionFailsBeforeFetch() = runBlocking {
        var reads = 0; var downloads = 0
        val tool = fixture(read = { reads++; error("unexpected") }, download = { downloads++; error("unexpected") })
        for (bad in listOf(
            """{"action":"catalog","page":1}""",
            """{"action":"catalog","page":"0"}""",
            """{"action":"catalog","url":"https://example.org"}""",
            """{"action":"catalog","kind":"executable"}""",
            """{"action":"download","creation_id":"$id","version":1,"item_id":"../plugin"}""",
            """{"action":"download","creation_id":"$id","version":1,"item_id":"P097"}""",
            """{"action":"detail","creation_id":"CM000001","version":1}""",
            """{"action":"detail","creation_id":"$id","version":0}""",
            """{"action":"submit"}""",
            """{"action":"local_catalog","owner":"another"}""",
            """{"action":"local_catalog","page":1}""",
            """{"action":"local_catalog","kind":"asset_pack"}""",
            """{"action":"local_read","installation_id":"$id"}""",
            """{"action":"local_read","installation_id":"../secret","expected_snapshot":"${"a".repeat(64)}"}""",
            """{"action":"local_read","installation_id":"$id","expected_snapshot":"${"a".repeat(64)}","path":"/secret"}""",
        )) assertTrue(bad, runCatching { tool.execute(args(bad)) }.isFailure)
        assertEquals(0, reads); assertEquals(0, downloads)
    }

    @Test fun catalogueReturnsOneSheetAndNeverDownloadsOriginals() = runBlocking {
        var images = 0
        val result = fixture(image = { images++; "file:///one.png" }).execute(args("""{"action":"catalog"}"""))
        assertEquals(1, images); assertEquals(1, result.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(0, receipt(result)["original_items_downloaded"]!!.jsonPrimitive.int)
        assertEquals("attached", receipt(result)["preview_status"]!!.jsonPrimitive.content)
    }

    @Test fun nonVisionAndUnavailablePreviewDoNotClaimVisualInspection() = runBlocking {
        val noVision = fixture(vision = false, image = { error("must_not_fetch_image") })
            .execute(args("""{"action":"catalog"}"""))
        assertEquals("model_has_no_image_input", receipt(noVision)["preview_status"]!!.jsonPrimitive.content)
        assertTrue(noVision.none { it is UIMessagePart.Image })
        val failed = fixture(image = { error("transient") }).execute(args("""{"action":"catalog"}"""))
        assertEquals("unavailable", receipt(failed)["preview_status"]!!.jsonPrimitive.content)
        assertFalse(receipt(failed)["preview_attached"]!!.jsonPrimitive.boolean)
    }

    @Test fun disabledOrRevokedAccessDoesNotReturnOrImportData() = runBlocking {
        var reads = 0; var images = 0
        val off = fixture(enabled = { false }, read = { reads++; error("unexpected") })
        assertTrue(runCatching { off.execute(args("""{"action":"guide"}""")) }.isFailure)
        assertEquals(0, reads)
        var allowed = true
        val revoked = fixture(enabled = { allowed }, read = { allowed = false; buildJsonObject { put("overview", sheet) } },
            image = { images++; "file:///not-returned.png" })
        assertTrue(runCatching { revoked.execute(args("""{"action":"catalog"}""")) }.isFailure)
        assertEquals(0, images)
    }

    @Test fun exactSelectionPreservesVersionAndItemAndNeverFetchesContactSheet() = runBlocking {
        var selected: CreationMarketRequest? = null
        val tool = fixture(read = { error("no_read_callback") }, image = { error("no_image") }, download = {
            selected = it; buildJsonObject { put("status", "pending_import") }
        })
        val output = tool.execute(args("""{"action":"download","creation_id":"$id","version":7,"item_id":"P096"}"""))
        assertEquals(id, selected!!.creationId); assertEquals(7, selected!!.version); assertEquals("P096", selected!!.itemId)
        assertEquals("pending_import", receipt(output)["status"]!!.jsonPrimitive.content)
    }

    @Test fun cancellationIsNotConvertedToSuccessfulMetadataOnlyResponse() = runBlocking {
        val tool = fixture(image = { throw CancellationException("cancelled") })
        val failure = runCatching { tool.execute(args("""{"action":"catalog"}""")) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun nextPageRequiresStableRevisionAndGuideRequiresNoAccountNetwork() = runBlocking {
        val revision = "a".repeat(64)
        val request = parseCreationMarketRequest(args("""{"action":"catalog","page":2,"catalog_revision":"$revision","kind":"plugin","q":"文字"}"""))
        assertEquals(revision, request.catalogRevision); assertEquals(2, request.page)
        val guide = fixture(read = { error("no_network") }).execute(args("""{"action":"guide"}"""))
        assertTrue((guide.single() as UIMessagePart.Text).text.contains("默认关闭"))
    }

    @Test fun localReadsAreRoutedWithoutAccountNetworkAndRetainVisionCapability() = runBlocking {
        val requests = mutableListOf<CreationMarketRequest>()
        val tool = fixture(vision = false, read = { error("no_network_or_login") }, local = { request, vision ->
            assertFalse(vision); requests += request; listOf(UIMessagePart.Text("{\"ok\":true}"))
        })
        tool.execute(args("""{"action":"local_catalog"}"""))
        tool.execute(args("""{"action":"local_read","installation_id":"$id","expected_snapshot":"${"a".repeat(64)}"}"""))
        assertEquals(listOf("local_catalog", "local_read"), requests.map { it.action })
        assertEquals(id, requests.last().installationId)
    }

    @Test fun disabledLocalActionsDoNotReadFilesAndRevocationDoesNotReturnPayload() = runBlocking {
        var calls = 0
        val off = fixture(enabled = { false }, local = { _, _ -> calls++; error("must_not_read") })
        assertTrue(runCatching { off.execute(args("""{"action":"local_catalog"}""")) }.isFailure)
        assertEquals(0, calls)
        var allowed = true
        val revoked = fixture(enabled = { allowed }, local = { _, _ -> allowed = false; listOf(UIMessagePart.Text("private")) })
        assertTrue(runCatching { revoked.execute(args("""{"action":"local_catalog"}""")) }.isFailure)
    }

    @Test fun schemaOmitsEmptyEnumWhileParserAcceptsOmittedAndEmptyKind() = runBlocking {
        val kindSchema = creationMarketToolParameters().properties["kind"]!!.jsonObject
        val kindEnum = kindSchema["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse(kindEnum.contains(""))
        assertEquals(listOf("design", "sticker", "avatar_frame", "asset_pack", "image", "vector", "theme", "plugin", "font"), kindEnum)

        val requests = mutableListOf<CreationMarketRequest>()
        val tool = fixture(read = { req -> requests += req; buildJsonObject { put("overview", sheet) } })
        tool.execute(args("""{"action":"catalog"}"""))
        tool.execute(args("""{"action":"catalog","kind":""}"""))
        assertEquals(listOf("", ""), requests.map { it.kind })
    }
}
