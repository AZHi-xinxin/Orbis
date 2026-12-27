package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.data.orbis.theme.THEME_FONT_SCOPE_ASSISTANT_ONLY
import me.rerere.rikkahub.data.orbis.theme.ThemeCustomFont
import me.rerere.rikkahub.data.orbis.theme.ThemeRepository
import me.rerere.rikkahub.data.orbis.theme.buildSyntheticSfnt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CreationFontMarketTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val fakePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )
    private val fakeImageInspector: (ByteArray) -> CreationImageInfo = { bytes ->
        if (bytes.contentEquals(fakePng)) CreationImageInfo(1200, 900, "image/png")
        else CreationImageInfo(0, 0, "")
    }

    private fun openLibrary(owner: String = "assistant-font"): CreationLocalLibrary {
        val creationsRoot = File(File(temp.root, "orbis-creations"), owner).apply { mkdirs() }
        val themesRoot = File(File(temp.root, "orbis-themes"), owner).apply { mkdirs() }
        val pluginsRoot = File(File(temp.root, "orbis-plugins"), owner).apply { mkdirs() }
        val themes = ThemeRepository(themesRoot) { 512L * 1024 * 1024 }
        val plugins = PluginRepository(pluginsRoot)
        return CreationLocalLibrary(
            root = creationsRoot,
            themes = themes,
            plugins = plugins,
            imageInspector = fakeImageInspector,
            fontPreviewRenderer = { _, _ -> fakePng },
        )
    }

    @Test
    fun fontPackageRoundTripValidatesTtfOtfOptionalPreviewAndRejectsMalformed() {
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "又及体")
        val otf = buildSyntheticSfnt(isOtf = true, familyName = "又及体OTF")
        val meta = CreationMetadata(
            title = "又及体",
            summary = "手写测试字体",
            license = "CC0-1.0",
            attribution = "作者",
            provenance = CreationProvenance("original", "原创手写"),
            tags = listOf("手写", "中文"),
        )

        // Valid TTF with preview.png
        val ttfManifest = CreationManifest(
            kind = "font",
            title = meta.title,
            summary = meta.summary,
            license = meta.license,
            attribution = meta.attribution,
            provenance = meta.provenance,
            tags = meta.tags,
            items = listOf(CreationItem("font", "又及体", "font", "font.ttf", creationSha(ttf), ttf.size, "font/ttf")),
            preview = CreationPreview("preview.png", creationSha(fakePng), fakePng.size, "image/png"),
        )
        val zipBytes = encodeCreationPackage(
            CreationArchive(ttfManifest, mapOf("font.ttf" to ttf, "preview.png" to fakePng)),
            fakeImageInspector,
        )
        val decoded = decodeCreationPackage(zipBytes, fakeImageInspector)
        assertEquals("font", decoded.manifest.kind)
        assertEquals("font.ttf", decoded.fontItem?.path)
        assertTrue(decoded.fontBytes!!.contentEquals(ttf))

        // Valid OTF without preview
        val otfManifest = ttfManifest.copy(
            items = listOf(CreationItem("font", "又及体OTF", "font", "font.otf", creationSha(otf), otf.size, "font/otf")),
            preview = null,
        )
        val decodedOtf = decodeCreationPackage(
            encodeCreationPackage(CreationArchive(otfManifest, mapOf("font.otf" to otf)), fakeImageInspector),
            fakeImageInspector,
        )
        assertEquals("font.otf", decodedOtf.fontItem?.path)

        // Reject wrong mediaType for font.ttf
        val badMime = ttfManifest.copy(
            items = listOf(CreationItem("font", "又及体", "font", "font.ttf", creationSha(ttf), ttf.size, "font/otf")),
            preview = null,
        )
        assertNotNull(runCatching {
            encodeCreationPackage(CreationArchive(badMime, mapOf("font.ttf" to ttf)), fakeImageInspector)
        }.exceptionOrNull())

        // Reject invalid item id
        val badId = ttfManifest.copy(
            items = listOf(CreationItem("P001", "又及体", "font", "font.ttf", creationSha(ttf), ttf.size, "font/ttf")),
            preview = null,
        )
        assertNotNull(runCatching {
            encodeCreationPackage(CreationArchive(badId, mapOf("font.ttf" to ttf)), fakeImageInspector)
        }.exceptionOrNull())
    }

    @Test
    fun prepareCandidateDownloadImportNeverAutoSwitchesAndLocalToolsWork() {
        val lib = openLibrary()
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "又及体")
        val localAsset = lib.themes.importFont(ttf, "ttf")

        // Local candidate lists stored font and packages with preview.png
        val candidate = lib.candidates().firstOrNull { it.kind == "font" && it.assetName == localAsset }
        assertNotNull(candidate)
        val meta = CreationMetadata("又及体", "五字手写样张", "CC-BY-4.0", "又及作者", CreationProvenance("original", "原创"))
        val publishPkg = lib.prepareCandidate(candidate!!, meta)
        assertEquals("font", publishPkg.kind)
        assertNotNull(publishPkg.previewBytes)
        assertEquals("font.ttf", publishPkg.fontItem?.path)

        // Download + import into a clean assistant library NEVER auto-switches customFont
        val targetLib = openLibrary("assistant-receiver")
        val source = CreationSourceRef(
            creationId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            version = 1,
            itemId = "font",
            packageSha256 = publishPkg.sha256,
            displayNumber = "CM000001",
            authorRef = "human:11111111-1111-1111-1111-111111111111",
        )
        val downloaded = targetLib.prepareDownloaded(
            manifest = publishPkg.manifest,
            files = mapOf("font.ttf" to ttf),
            selectedIds = setOf("font"),
            source = source,
        )
        val importer = CreationImporter(targetLib)
        val plan = importer.inspect(downloaded)
        val imported = importer.importNew(plan)
        assertEquals(localAsset, imported.fontAsset)
        assertFalse(imported.applied)
        assertNull(targetLib.themes.snapshot().customFont)
        assertTrue(targetLib.themes.fontAsset(localAsset).isFile)

        // AI local_catalog(kind="font") and local_read expose font_asset & active status
        val catalogReq = parseCreationMarketRequest(buildJsonObject {
            put("action", "local_catalog")
            put("kind", "font")
        })
        val localAccess = CreationMarketLocalAccess(targetLib) { true }
        val catalogJson = Json.parseToJsonElement(
            (localAccess.execute(catalogReq, supportsImages = false).first() as UIMessagePart.Text).text,
        ).jsonObject
        val row = catalogJson["items"]!!.jsonArray.single().jsonObject
        assertEquals("font", row["kind"]!!.jsonPrimitive.content)
        val installId = row["installation_id"]!!.jsonPrimitive.content
        val snapshot = row["expected_snapshot"]!!.jsonPrimitive.content

        val readReq = parseCreationMarketRequest(buildJsonObject {
            put("action", "local_read")
            put("installation_id", installId)
            put("expected_snapshot", snapshot)
        })
        val readJson = Json.parseToJsonElement(
            (localAccess.execute(readReq, supportsImages = false).first() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals(localAsset, readJson["font_asset"]!!.jsonPrimitive.content)
        assertFalse(readJson["active"]!!.jsonPrimitive.boolean)

        // Once active as customFont, local management blocks deletion
        val management = CreationLocalManagement(targetLib)
        targetLib.themes.setCustomFont(ThemeCustomFont(localAsset, "又及体", THEME_FONT_SCOPE_ASSISTANT_ONLY))
        val activeRow = management.installed().single { it.installation.id == installId }
        assertFalse(activeRow.canDelete)
        assertEquals(listOf("active_custom_font"), activeRow.references)
        assertNotNull(runCatching { management.deleteInstallation(installId, activeRow.expectedSnapshot) }.exceptionOrNull())

        // Clearing active font unlocks deletion and removes font file
        targetLib.themes.setCustomFont(null)
        val removableRow = management.installed().single { it.installation.id == installId }
        assertTrue(removableRow.canDelete)
        val del = management.deleteInstallation(installId, removableRow.expectedSnapshot)
        assertTrue(del.importedContentDeleted)
        assertFalse(targetLib.themes.fontAsset(localAsset).exists())

        // Request parser accepts remote font catalog, guide(kind="font"), and download(item_id="font")
        assertEquals("font", parseCreationMarketRequest(buildJsonObject { put("action", "catalog"); put("kind", "font") }).kind)
        assertEquals("font", parseCreationMarketRequest(buildJsonObject { put("action", "guide"); put("kind", "font") }).kind)
        assertEquals("font", parseCreationMarketRequest(buildJsonObject {
            put("action", "download")
            put("creation_id", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
            put("version", 1)
            put("item_id", "font")
        }).itemId)
    }

    @Test
    fun prepareFileAcceptsRawTtfBytes() {
        val lib = openLibrary("assistant-raw")
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "RawFont")
        val meta = CreationMetadata("RawFont", "直接选 TTF", "CC0-1.0", "", CreationProvenance("original", "原创"))
        val pkg = lib.prepareFile(ttf, meta)
        assertEquals("font", pkg.kind)
        assertEquals("font.ttf", pkg.fontItem?.path)
        assertNotNull(pkg.previewBytes)
    }

    @Test
    fun aiCanPrepareFontSubmissionDraftForHumanConfirmationWithoutUploading() {
        val lib = openLibrary("assistant-submit")
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "星辰体")
        val asset = lib.themes.importFont(ttf, "ttf")
        val req = parseCreationMarketRequest(buildJsonObject {
            put("action", "prepare_font_submission")
            put("asset", asset)
            put("title", "星辰体")
            put("summary", "AI 自制手写体，含星星连字变体")
            put("license", "CC-BY-4.0")
            put("attribution", "AI 作者")
            put("provenance_type", "original")
            put("provenance_source", "使用小笔原创制作")
        })
        val access = CreationMarketLocalAccess(lib) { true }
        val res = Json.parseToJsonElement(
            (access.execute(req, supportsImages = false).first() as UIMessagePart.Text).text,
        ).jsonObject
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        assertEquals("submission_draft_prepared", res["status"]!!.jsonPrimitive.content)
        assertFalse(res["uploaded"]!!.jsonPrimitive.boolean)
        assertFalse(res["network_used"]!!.jsonPrimitive.boolean)
        val draftId = res["draft_id"]!!.jsonPrimitive.content

        val drafts = lib.listPublishDraftSummaries("font")
        assertEquals(1, drafts.size)
        assertEquals(draftId, drafts.single().id)
        assertEquals("星辰体", drafts.single().title)
        assertTrue(drafts.single().available)
        val loadedDraft = lib.openPublishDraft(draftId)
        assertEquals(res["package_sha256"]!!.jsonPrimitive.content, loadedDraft.sha256)
        assertTrue(lib.completePublishDraftByHash(loadedDraft.sha256))
        assertTrue(lib.listPublishDraftSummaries("font").isEmpty())
    }

    @Test
    fun fontUpgradePreservesPreviousVersionAttributionAndLicenseForResubmission() {
        val publisher = openLibrary("assistant-pub")
        val ttfV1 = buildSyntheticSfnt(isOtf = false, familyName = "星辰体一版")
        val ttfV2 = buildSyntheticSfnt(isOtf = false, familyName = "星辰体二版")
        val assetV1 = publisher.themes.importFont(ttfV1, "ttf")
        val assetV2 = publisher.themes.importFont(ttfV2, "ttf")
        val metaV1 = CreationMetadata("星辰体", "第一版", "CC-BY-4.0", "原作者甲", CreationProvenance("original", "原创一版"))
        val metaV2 = CreationMetadata("星辰体", "第二版", "CC-BY-4.0", "原作者甲·增补", CreationProvenance("original", "原创二版"))
        val pkgV1 = publisher.prepareCandidate(CreationLocalCandidate(assetV1, "font", "星辰体", assetName = assetV1), metaV1)
        val pkgV2 = publisher.prepareCandidate(CreationLocalCandidate(assetV2, "font", "星辰体", assetName = assetV2), metaV2)

        val receiver = openLibrary("assistant-recv-upg")
        val creationId = "12345678-1234-4234-8234-1234567890ab"
        val srcV1 = CreationSourceRef(creationId, 1, "font", pkgV1.sha256, "CM000010", "human:11111111-1111-1111-1111-111111111111")
        val srcV2 = CreationSourceRef(creationId, 2, "font", pkgV2.sha256, "CM000010", "human:11111111-1111-1111-1111-111111111111")

        val dlV1 = receiver.prepareDownloaded(pkgV1.manifest, mapOf("font.ttf" to ttfV1), setOf("font"), srcV1)
        val importer = CreationImporter(receiver)
        importer.importNew(importer.inspect(dlV1))

        val dlV2 = receiver.prepareDownloaded(pkgV2.manifest, mapOf("font.ttf" to ttfV2), setOf("font"), srcV2)
        val planV2 = importer.inspect(dlV2)
        assertTrue(planV2.canUpdate)
        importer.update(planV2, planV2.expectedLocalFingerprint)

        // Old v1 font file still exists on disk and retains v1 attribution & license when re-packaged
        val rePackedOld = receiver.prepareCandidate(
            CreationLocalCandidate(assetV1, "font", "衍生包", assetName = assetV1),
            CreationMetadata("衍生包", "保留原署名", "CC0-1.0", "", CreationProvenance("derived", "基于星辰体")),
        )
        val fontItem = rePackedOld.fontItem!!
        assertEquals("CC-BY-4.0", fontItem.license)
        assertEquals("原作者甲", fontItem.attribution)
        assertEquals("原创一版", fontItem.provenance?.source)
    }

    @Test
    fun multiAssistantDraftAuthorMatchesByUniqueLocalKeyOnly() {
        val aiA = buildJsonObject {
            put("id", "comm-ai-a")
            put("kind", "ai")
            put("local_key", "local-assistant-a")
            put("name", "甲助手")
        }
        val aiB = buildJsonObject {
            put("id", "comm-ai-b")
            put("kind", "ai")
            put("local_key", "local-assistant-b")
            put("name", "乙助手")
        }
        // Swapped order still resolves strictly to matching local_key, never blindly first element.
        assertEquals("ai:comm-ai-b", me.rerere.rikkahub.ui.pages.orbis.market.resolvePreferredAiDraftAuthor("local-assistant-b", listOf(aiA, aiB)))
        assertEquals("ai:comm-ai-b", me.rerere.rikkahub.ui.pages.orbis.market.resolvePreferredAiDraftAuthor("local-assistant-b", listOf(aiB, aiA)))
        // Unbound assistant returns null (forces explicit human selection instead of defaulting to aiA).
        assertNull(me.rerere.rikkahub.ui.pages.orbis.market.resolvePreferredAiDraftAuthor("local-assistant-unbound", listOf(aiA, aiB)))
        // Duplicate local_key is ambiguous -> null.
        val dupB = buildJsonObject {
            put("id", "comm-ai-b2")
            put("kind", "ai")
            put("local_key", "local-assistant-b")
            put("name", "乙助手副本")
        }
        assertNull(me.rerere.rikkahub.ui.pages.orbis.market.resolvePreferredAiDraftAuthor("local-assistant-b", listOf(aiA, aiB, dupB)))
    }

    @Test
    fun completedPublishDraftReopensOnRegenerateAndRepackagingEditsMetadataCleanly() {
        val lib = openLibrary("assistant-draft-reopen")
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "星河体")
        val asset = lib.themes.importFont(ttf, "ttf")
        val meta = CreationMetadata("星河体", "初版简介", "CC0-1.0", "", CreationProvenance("original", "原创"))
        val cand = CreationLocalCandidate(asset, "font", "星河体", assetName = asset)

        val first = lib.prepareCandidate(cand, meta)
        assertEquals(1, lib.listPublishDraftSummaries("font").size)
        assertTrue(lib.completePublishDraftByHash(first.sha256))
        assertEquals(0, lib.listPublishDraftSummaries("font").size)

        // Preparing the exact same candidate again reopens the draft so it is visible for human confirmation.
        val second = lib.prepareCandidate(cand, meta)
        assertEquals(first.localDraftId, second.localDraftId)
        assertEquals(1, lib.listPublishDraftSummaries("font").size)

        // Editing title twice replaces superseded intermediate drafts cleanly, syncs item.name, and leaves 0 drafts after submit.
        val edited1 = lib.repackageDraftWithMetadata(
            second,
            meta.copy(title = "星河体·改稿一", license = "CC-BY-4.0", attribution = "AI 原创"),
        )
        assertEquals("星河体·改稿一", edited1.title)
        assertEquals("星河体·改稿一", edited1.fontItem?.name)
        assertEquals(1, lib.listPublishDraftSummaries("font").size)

        val edited2 = lib.repackageDraftWithMetadata(
            edited1,
            meta.copy(title = "星河体·改稿二", license = "CC-BY-4.0", attribution = "AI 原创"),
        )
        assertEquals("星河体·改稿二", edited2.title)
        assertEquals("星河体·改稿二", edited2.fontItem?.name)
        assertEquals("CC-BY-4.0", edited2.archive.manifest.license)
        assertTrue(edited2.fontBytes!!.contentEquals(ttf))
        assertEquals(1, lib.listPublishDraftSummaries("font").size)
        assertTrue(lib.completePublishDraftByHash(edited2.sha256))
        assertTrue(lib.listPublishDraftSummaries("font").isEmpty())
    }

    @Test
    fun reimportingHistoricalVersionDeduplicatesInsteadOfMintingNewInstallations() {
        val publisher = openLibrary("assistant-pub-hist")
        val ttfV1 = buildSyntheticSfnt(isOtf = false, familyName = "溯光一版")
        val ttfV2 = buildSyntheticSfnt(isOtf = false, familyName = "溯光二版")
        val assetV1 = publisher.themes.importFont(ttfV1, "ttf")
        val assetV2 = publisher.themes.importFont(ttfV2, "ttf")
        val metaV1 = CreationMetadata("溯光体", "第一版", "CC0-1.0", "", CreationProvenance("original", "原创"))
        val metaV2 = CreationMetadata("溯光体", "第二版", "CC0-1.0", "", CreationProvenance("original", "原创二版"))
        val pkgV1 = publisher.prepareCandidate(CreationLocalCandidate(assetV1, "font", "溯光体", assetName = assetV1), metaV1)
        val pkgV2 = publisher.prepareCandidate(CreationLocalCandidate(assetV2, "font", "溯光体", assetName = assetV2), metaV2)

        val receiver = openLibrary("assistant-recv-hist")
        val cid = "99999999-1234-4234-8234-1234567890ab"
        val srcV1 = CreationSourceRef(cid, 1, "font", pkgV1.sha256, "CM000021", "human:11111111-1111-1111-1111-111111111111")
        val srcV2 = CreationSourceRef(cid, 2, "font", pkgV2.sha256, "CM000021", "human:11111111-1111-1111-1111-111111111111")
        val dlV1 = receiver.prepareDownloaded(pkgV1.manifest, mapOf("font.ttf" to ttfV1), setOf("font"), srcV1)
        val dlV2 = receiver.prepareDownloaded(pkgV2.manifest, mapOf("font.ttf" to ttfV2), setOf("font"), srcV2)

        val importer = CreationImporter(receiver)
        val r1 = importer.importNew(importer.inspect(dlV1))
        assertEquals(1, receiver.state().installations.size)
        assertFalse(r1.applied)
        val r2 = importer.importNew(importer.inspect(dlV1))
        assertEquals("already_imported", r2.status)
        assertEquals(1, receiver.state().installations.size)
        val r3 = importer.importNew(importer.inspect(dlV2))
        assertEquals(2, receiver.state().installations.size)
        assertFalse(r3.applied)
        // Re-importing historical v1 twice must reuse v1 installation instead of creating records 3 and 4.
        val r4 = importer.importNew(importer.inspect(dlV1))
        assertEquals("already_imported", r4.status)
        assertEquals(2, receiver.state().installations.size)
        val r5 = importer.importNew(importer.inspect(dlV1))
        assertEquals("already_imported", r5.status)
        assertEquals(2, receiver.state().installations.size)
    }
}
