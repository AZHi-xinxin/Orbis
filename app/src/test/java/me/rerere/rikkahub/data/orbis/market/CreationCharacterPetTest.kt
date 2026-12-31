package me.rerere.rikkahub.data.orbis.market

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.orbis.character.*
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.data.orbis.theme.ThemeRepository
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CreationCharacterPetTest {
    @get:Rule val temporary = TemporaryFolder()
    private val inspect: (ByteArray) -> CreationImageInfo = { CreationImageInfo(1080, 840, "image/png") }

    private fun library(owner: String = "owner") = CreationLocalLibrary(
        File(temporary.root, "orbis-creations/$owner"),
        ThemeRepository(File(temporary.root, "orbis-themes/$owner")),
        PluginRepository(File(temporary.root, "orbis-plugins/$owner")),
        inspect,
    )

    private fun buildPetZip(
        title: String = "知序",
        colorModel: String? = BuiltinCharacter.COLOR_MODEL_AXU,
        greeting: String = "",
        payloadPadBytes: Int = 0,
    ): ByteArray {
        val basePng = ByteArray(64 + payloadPadBytes).also { Random(42L).nextBytes(it) }
        val sha = characterSha(basePng)
        val asset = CharacterAsset(
            id = "pet_stand",
            kind = CharacterAssetKind.POSE,
            tag = "pose-stand",
            sha256 = sha,
            width = 432,
            height = 432,
            emotion = "calm",
            colorModel = colorModel,
        )
        val pack = CharacterPack(title = title, sha256 = sha, width = 432, height = 432)
        val pres = CharacterPresentation(assets = listOf(asset), greeting = greeting)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(CharacterStore.json.encodeToString(pack).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("portrait.png"))
            zip.write(basePng)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("presentation.json"))
            zip.write(CharacterStore.json.encodeToString(pres).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("asset-$sha.png"))
            zip.write(basePng)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun buildCreationArchive(petZip: ByteArray, previewPng: ByteArray? = "synthetic-preview-png".toByteArray()): CreationArchive {
        val files = linkedMapOf("character_pet.zip" to petZip)
        val preview = previewPng?.let {
            files["preview.png"] = it
            CreationPreview("preview.png", creationSha(it), it.size, "image/png")
        }
        val manifest = CreationManifest(
            kind = "character_pet",
            title = "知序 · 深海来电",
            summary = "官方桌宠测试包",
            license = "CC-BY-4.0",
            attribution = "Orbis · 阿序",
            provenance = CreationProvenance("derived", "测试来源"),
            tags = listOf("桌宠", "换色"),
            items = listOf(
                CreationItem(
                    id = "character_pet",
                    name = "知序 · 深海来电",
                    kind = "character_pet",
                    path = "character_pet.zip",
                    sha256 = creationSha(petZip),
                    bytes = petZip.size,
                    mediaType = "application/zip",
                )
            ),
            preview = preview,
        )
        return CreationArchive(manifest, files)
    }

    @Test fun characterPetBundleRoundTripsImportsToLibraryAndWardrobeAndDeletesCleanly() {
        val petZip = buildPetZip()
        val archive = buildCreationArchive(petZip)
        val encoded = encodeCreationPackage(archive, inspect)
        val decoded = decodeCreationPackage(encoded, inspect)
        assertEquals("character_pet", decoded.manifest.kind)
        assertArrayEquals(petZip, decoded.characterPetBytes)

        val lib = library("petowner")
        val source = CreationSourceRef(
            creationId = "4ce0c810-6613-4423-b800-ca1b916bfb72",
            version = 1,
            itemId = "character_pet",
            packageSha256 = creationSha(encoded),
            displayNumber = "CM000081",
            authorRef = "ai:0b1fc0e3-366d-4275-a0a5-edb4b11511dd",
        )
        val prepared = lib.prepareDownloaded(decoded.manifest.json(), decoded.files, setOf("character_pet"), source)
        val importer = CreationImporter(lib)
        val plan = importer.inspect(prepared)
        assertFalse(plan.alreadyImported)
        assertNull(plan.conflict)

        val result = importer.importNew(plan)
        assertEquals("imported_pending_confirmation", result.status)
        assertNotNull(result.characterPetFile)
        assertTrue(result.characterPetFile!!.endsWith(".character_pet.zip"))

        val mgmt = CreationLocalManagement(lib)
        val installed = mgmt.installed().single()
        assertEquals("character_pet", installed.installation.kind)
        assertTrue(installed.present)
        assertTrue(installed.canDelete)

        // Read verified pet ZIP back from offline local library and install into wardrobe.
        val offlineBytes = mgmt.characterPetBytes(installed.installation.id, installed.expectedSnapshot)
        assertArrayEquals(petZip, offlineBytes)
        val ownerUuid = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val charStore = CharacterStore(temporary.root, ownerUuid)
        val wardrobe = CharacterWardrobeStore(temporary.root, ownerUuid)
        val draft = CharacterArchive.read(offlineBytes.inputStream())
        val batch = wardrobe.importGalleryToWardrobe(charStore, draft, 0L, outfitName = prepared.title, activate = true)
        assertEquals("知序 · 深海来电", batch.activatedName)
        assertEquals(BuiltinCharacter.COLOR_MODEL_AXU, batch.profile.presentation.assets.single().colorModel)

        // Deleting local market copy removes the cached zip cleanly without breaking wardrobe.
        val del = mgmt.deleteInstallation(installed.installation.id, installed.expectedSnapshot)
        assertTrue(del.fileDeleted)
        assertTrue(mgmt.installed().isEmpty())
        assertEquals(1, wardrobe.read().outfits.size)
    }

    @Test fun characterPetRejectsPrivateGreetingAndSupportsLargerThan10MiBInnerZip() {
        val leaky = buildPetZip(greeting = "private user greeting")
        assertThrows(IllegalArgumentException::class.java) {
            buildCreationArchive(leaky).validate(inspect)
        }

        // Verify >10 MiB inner character_pet.zip passes both central-directory and streaming decode limits (up to 32 MiB).
        val largePet = buildPetZip(payloadPadBytes = 11 * 1024 * 1024)
        assertTrue("Expected >10 MiB inner zip, got ${largePet.size}", largePet.size > CREATION_IMAGE_BYTES)
        val encoded = encodeCreationPackage(buildCreationArchive(largePet), inspect)
        val decoded = decodeCreationPackage(encoded, inspect)
        assertEquals(largePet.size, decoded.characterPetBytes!!.size)
    }

    @Test fun aiCreationMarketToolsStillExcludeCharacterPet() {
        val args = JsonObject(mapOf("action" to kotlinx.serialization.json.JsonPrimitive("catalog"), "kind" to kotlinx.serialization.json.JsonPrimitive("character_pet")))
        assertThrows(IllegalArgumentException::class.java) { parseCreationMarketRequest(args) }
    }

    private fun inspectPngIhdr(bytes: ByteArray): CreationImageInfo {
        require(bytes.size >= 24 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) { "not_png" }
        val buf = ByteBuffer.wrap(bytes, 16, 8)
        return CreationImageInfo(buf.int, buf.int, "image/png")
    }

    @Test fun realPublishedPetBundlesDecodeImportAndSwitchWardrobe() {
        val dirPath = (System.getenv("ORBIS_PET_BUNDLES_DIR") ?: System.getProperty("orbisPetBundlesDir"))?.takeIf { it.isNotBlank() }
        Assume.assumeTrue("ORBIS_PET_BUNDLES_DIR not set; skipping local 4-pack integration test", dirPath != null)
        val dir = File(dirPath!!)
        assertTrue("Bundle directory missing: $dirPath", dir.isDirectory)

        val expected = listOf(
            Triple("axu", 49, setOf(BuiltinCharacter.COLOR_MODEL, BuiltinCharacter.COLOR_MODEL_AXU)),
            Triple("maple", 16, emptySet()),
            Triple("ink", 16, emptySet()),
            Triple("lune", 16, emptySet()),
        )
        val ownerUuid = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val lib = library("real4pets")
        val importer = CreationImporter(lib)
        val mgmt = CreationLocalManagement(lib)
        val charStore = CharacterStore(temporary.root, ownerUuid)
        val wardrobe = CharacterWardrobeStore(temporary.root, ownerUuid)
        val summaryLines = mutableListOf<String>()
        val outfitIds = linkedMapOf<String, String>()

        expected.forEachIndexed { idx, (slug, assetCount, expectedModels) ->
            val bundleFile = File(dir, "$slug.zip")
            assertTrue("Missing bundle: ${bundleFile.name}", bundleFile.isFile)
            val raw = bundleFile.readBytes()
            val decoded = decodeCreationPackage(raw, ::inspectPngIhdr)
            assertEquals("character_pet", decoded.manifest.kind)
            assertNotNull("Expected preview.png in $slug", decoded.files["preview.png"])

            val src = CreationSourceRef(
                creationId = "00000000-0000-4000-8000-00000000000${idx + 1}",
                version = 1,
                itemId = "character_pet",
                packageSha256 = creationSha(raw),
                displayNumber = "CM00008${idx + 1}",
                authorRef = "ai:0b1fc0e3-366d-4275-a0a5-edb4b11511dd",
            )
            val prepared = lib.prepareDownloaded(decoded.manifest.json(), decoded.files, setOf("character_pet"), src)
            val importRes = importer.importNew(importer.inspect(prepared))
            assertEquals("imported_pending_confirmation", importRes.status)

            val installed = mgmt.installed().first { it.installation.source?.displayNumber == src.displayNumber }
            val innerBytes = mgmt.characterPetBytes(installed.installation.id, installed.expectedSnapshot)
            val draft = CharacterArchive.read(innerBytes.inputStream())
            assertTrue("$slug must be widget gallery", draft.isWidgetGallery())
            val pres = requireNotNull(draft.presentation)
            assertEquals("$slug asset count mismatch", assetCount, pres.assets.size)
            assertTrue("$slug must have ambient art", pres.hasAmbientArt)
            assertEquals("$slug color models mismatch", expectedModels, pres.assets.mapNotNull { it.colorModel }.toSet())

            val rev = charStore.read().revision
            val batch = wardrobe.importGalleryToWardrobe(charStore, draft, rev, outfitName = prepared.title, activate = true)
            assertEquals(idx + 1, batch.wardrobe.outfits.size)
            val activeId = requireNotNull(batch.wardrobe.resolvedActiveOutfitId(batch.profile))
            assertEquals(batch.wardrobe.activeOutfitId, activeId)
            outfitIds[slug] = activeId
            summaryLines += """{"slug":"$slug","title":"${prepared.title}","bundleBytes":${raw.size},"innerZipBytes":${innerBytes.size},"assetCount":${pres.assets.size},"hasAmbientArt":${pres.hasAmbientArt},"colorModels":[${expectedModels.sorted().joinToString(",") { "\"$it\"" }}]}"""
        }

        // Switch back to axu and verify all 49 assets + previous 3 outfits remain intact in wardrobe.
        val axuId = outfitIds.getValue("axu")
        val (switchedProfile, switchedWardrobe) = wardrobe.activateOutfit(charStore, axuId, charStore.read().revision)
        assertEquals(4, switchedWardrobe.outfits.size)
        assertEquals(axuId, switchedWardrobe.resolvedActiveOutfitId(switchedProfile))
        assertEquals(49, switchedProfile.presentation.assets.size)
        assertEquals(setOf(BuiltinCharacter.COLOR_MODEL, BuiltinCharacter.COLOR_MODEL_AXU), switchedProfile.presentation.assets.mapNotNull { it.colorModel }.toSet())
        // Verify maple outfit was preserved intact when switching away & back.
        assertEquals(16, switchedWardrobe.outfits.first { it.id == outfitIds.getValue("maple") }.assets.size)

        (System.getenv("ORBIS_PET_BUNDLES_RECEIPT") ?: System.getProperty("orbisPetBundlesReceipt"))?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).writeText("""{"ok":true,"verifiedCount":4,"wardrobeOutfits":${switchedWardrobe.outfits.size},"switchedBackToAxuAssets":${switchedProfile.presentation.assets.size},"packs":[${summaryLines.joinToString(",")}]}""")
        }
    }
}
