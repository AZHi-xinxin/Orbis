package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class CharacterWardrobeTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val store by lazy { CharacterStore(folder.root, owner) }
    private val wardrobe by lazy { CharacterWardrobeStore(folder.root, owner) }

    private fun fakePng(tag: String): ByteArray {
        // Minimal valid 24-byte+ PNG header (50x50 IHDR) + unique trailing marker for distinct SHA-256.
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        out.write(byteArrayOf(0, 0, 0, 13, 73, 72, 68, 82))
        out.write(byteArrayOf(0, 0, 0, 50, 0, 0, 0, 50))
        out.write(tag.toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    private fun galleryDraft(title: String, count: Int = 36): CharacterDraft {
        val bytesBySha = linkedMapOf<String, ByteArray>()
        val assets = mutableListOf<CharacterAsset>()
        // 9 ordinary poses + 9 expressions + 18 desktop pet poses = 36 assets (mirrors real 3-pack size)
        val totalPoses = (count - 9).coerceAtLeast(1)
        val dragTags = DragPose.entries.map { it.tag }
        repeat(totalPoses) { idx ->
            val png = fakePng("$title-pose-$idx")
            val sha = characterSha(png)
            bytesBySha[sha] = png
            val tag = if (idx < dragTags.size && totalPoses > dragTags.size) dragTags[idx] else "pose-custom-$idx"
            val id = if (idx == totalPoses - 1) "pose-neutral" else "p_$idx"
            assets += CharacterAsset(id, CharacterAssetKind.POSE, tag, sha, 50, 50)
        }
        repeat(minOf(9, count - totalPoses)) { idx ->
            val png = fakePng("$title-expr-$idx")
            val sha = characterSha(png)
            bytesBySha[sha] = png
            assets += CharacterAsset("e_$idx", CharacterAssetKind.EXPRESSION, "expression-e$idx", sha, 50, 50, "smile")
        }
        val firstPose = assets.last { it.kind == CharacterAssetKind.POSE }
        val pack = CharacterPack(title = title, sha256 = firstPose.sha256, width = 50, height = 50)
        return CharacterDraft(
            pack = pack,
            interactions = CharacterInteractions(lines = mapOf("head" to listOf("ignored-line-$title"))),
            png = bytesBySha.getValue(firstPose.sha256),
            presentation = CharacterPresentation(
                assets = assets,
                widgetAssetId = firstPose.id,
                greeting = "ignored-greeting-$title",
            ),
            assets = bytesBySha,
        )
    }

    private fun seedExistingOwner(): CharacterProfile {
        val portrait = fakePng("portrait")
        val card = fakePng("card-bg")
        val oldPose = fakePng("old-pose")
        val oldAsset = CharacterAsset("old_pose", CharacterAssetKind.POSE, "pose-neutral", characterSha(oldPose), 50, 50)
        val cardAsset = CharacterAsset("card_0", CharacterAssetKind.CARD, "card-custom", characterSha(card), 50, 50)
        val pres = CharacterPresentation(
            assets = listOf(cardAsset, oldAsset),
            widgetAssetId = oldAsset.id,
            card = cardAsset.id,
            scene = "study",
            widgetCardAlpha = 0.65f,
            widgetTextColor = "#FFEEDD",
            greeting = "keep-my-greeting",
            todayNote = "keep-today-note",
            todayNoteDate = "2026-12-29",
            widgetTouchBodyEnabled = true,
            widgetUnlockRefreshEnabled = true,
            widgetUnlockGreetings = listOf("keep-unlock-1"),
        )
        val installed = store.install(
            CharacterDraft(
                pack = CharacterPack(title = "初始形象", sha256 = characterSha(portrait), width = 50, height = 50),
                interactions = CharacterInteractions(lines = mapOf("head" to listOf("keep-my-line"))),
                png = portrait,
                presentation = pres,
                assets = mapOf(cardAsset.sha256 to card, oldAsset.sha256 to oldPose),
            ),
            expectedRevision = 0,
        )
        return store.save(
            installed.copy(
                presentation = installed.presentation.copy(
                    todayNote = "keep-today-note",
                    todayNoteDate = "2026-12-29",
                    widgetTouchBodyEnabled = true,
                    widgetUnlockRefreshEnabled = true,
                    widgetUnlockGreetings = listOf("keep-unlock-1"),
                )
            ),
            expectedRevision = installed.revision,
        )
    }

    @Test fun batchImportThreeFull36AssetOutfitsPreservesOriginalAndAllowsInstantSwitching() {
        val initial = seedExistingOwner()
        val knit = galleryDraft("套装 · 墨色针织", 36)
        val bear = galleryDraft("套装 · 小熊夜话", 36)
        val snow = galleryDraft("套装 · 霜角白羽", 36)

        val result = wardrobe.importMultipleGalleriesToWardrobe(
            store = store,
            drafts = listOf(null to knit, null to bear, null to snow),
            expectedRevision = initial.revision,
            activateFirst = true,
            now = 1_000L,
        )

        // Original gallery auto-preserved + 3 new 36-asset outfits = 4 coexisting outfits (total > 108 PNGs!)
        assertTrue(result.autoSavedOriginal)
        assertEquals(4, result.wardrobe.outfits.size)
        assertEquals(listOf("初始形象", "套装 · 墨色针织", "套装 · 小熊夜话", "套装 · 霜角白羽"), result.wardrobe.outfits.map { it.name })
        assertEquals("套装 · 墨色针织", result.activatedName)
        assertEquals(result.wardrobe.outfits[1].id, result.wardrobe.activeOutfitId)
        assertTrue(result.wardrobe.outfits[1].hasAmbientArt)
        assertNotNull(wardrobe.previewFile(result.wardrobe.outfits[1]))

        // Active profile stays well within 64-asset cap (36 + 1 card = 37) and preserves all personal config.
        assertEquals(37, result.profile.presentation.assets.size)
        assertEquals("keep-my-greeting", result.profile.presentation.greeting)
        assertEquals("keep-today-note", result.profile.presentation.todayNote)
        assertEquals(listOf("keep-unlock-1"), result.profile.presentation.widgetUnlockGreetings)
        assertEquals(initial.interactions, result.profile.interactions)
        assertEquals(initial.pack, result.profile.pack)
        assertEquals("#FFEEDD", result.profile.presentation.widgetTextColor)

        // CharacterBackup must still pass 100% cleanly alongside populated wardrobe!
        val stagedDir = folder.newFolder("backup-stage")
        val noBackupTarget = File(stagedDir, "no-backup").apply { mkdirs() }
        CharacterBackup.stageSnapshot(folder.root, noBackupTarget, setOf(owner))
        CharacterBackup.validateStaged(stagedDir, setOf(owner))

        // Switch to Bear -> Snow -> Back to Original -> Verify exact PNGs & preserved personal config.
        val (bearProfile, bearState) = wardrobe.activateOutfit(store, result.wardrobe.outfits[2].id, result.profile.revision, 2_000L)
        assertEquals(bearState.outfits[2].id, bearState.activeOutfitId)
        assertEquals(37, bearProfile.presentation.assets.size)
        assertEquals("keep-my-greeting", bearProfile.presentation.greeting)

        val (origProfile, origState) = wardrobe.activateOutfit(store, result.wardrobe.outfits[0].id, bearProfile.revision, 3_000L)
        assertEquals(origState.outfits[0].id, origState.activeOutfitId)
        assertEquals(2, origProfile.presentation.assets.size) // 1 card + 1 original pose
        assertEquals(initial.presentation.assets.map { it.sha256 }.toSet(), origProfile.presentation.assets.map { it.sha256 }.toSet())

        // Desktop pet cycleNextOutfit walks through outfits smoothly.
        val cycled = wardrobe.cycleNextOutfit(store, 4_000L)
        assertNotNull(cycled)
        assertEquals("套装 · 墨色针织", cycled!!.name)
        assertEquals(result.wardrobe.outfits[1].id, wardrobe.read().activeOutfitId)
    }

    @Test fun renameDeleteAndReimportSameNameGcUnusedPngsSafely() {
        val initial = seedExistingOwner()
        val a = galleryDraft("造型甲", 4)
        val b = galleryDraft("造型乙", 4)
        val batch = wardrobe.importMultipleGalleriesToWardrobe(
            store, listOf(null to a, null to b), initial.revision, activateFirst = true, now = 100L,
        )
        assertEquals(3, batch.wardrobe.outfits.size)

        val renamed = wardrobe.renameOutfit(batch.wardrobe.outfits[1].id, "造型甲改名", 200L)
        assertEquals("造型甲改名", renamed.outfits[1].name)

        // Re-importing same name updates in place rather than duplicating.
        val a2 = galleryDraft("造型甲改名", 4)
        val reimported = wardrobe.importGalleryToWardrobe(store, a2, batch.profile.revision, now = 300L)
        assertEquals(3, reimported.wardrobe.outfits.size)

        // Deleting non-active outfit cleans its unreferenced PNGs without disturbing active profile.
        val bOutfit = reimported.wardrobe.outfits.single { it.name == "造型乙" }
        val bHashes = bOutfit.assets.map { it.sha256 }.toSet()
        val afterDel = wardrobe.deleteOutfit(bOutfit.id)
        assertEquals(2, afterDel.outfits.size)
        val wardrobeDir = File(File(folder.root, CharacterWardrobeStore.NAMESPACE), owner)
        bHashes.forEach { sha -> assertFalse(File(wardrobeDir, "$sha.png").exists()) }
        assertEquals(reimported.profile, store.read())
    }

    @Test fun saveCurrentAsOutfitAndRejectNonGallery() {
        val initial = seedExistingOwner()
        val saved = wardrobe.saveCurrentAsOutfit(store, "手工搭配", 500L)
        assertEquals(1, saved.outfits.size)
        assertEquals("手工搭配", saved.outfits.single().name)
        assertNull(wardrobe.cycleNextOutfit(store, 600L))

        val roomPack = galleryDraft("含房间", 3).let { d ->
            d.copy(presentation = d.presentation!!.copy(
                assets = d.presentation.assets.mapIndexed { i, a ->
                    if (i == 0) a.copy(kind = CharacterAssetKind.ROOM_DAY) else a
                }
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            wardrobe.importGalleryToWardrobe(store, roomPack, initial.revision)
        }
    }

    @Test fun adaptiveDecodeSampleSizePreservesCompactSpritesAndBoundsLargeOnes() {
        // 384px pet poses and 432px widget poses stay native 1x instead of being crushed to 108px by hardcoded inSampleSize=4.
        assertEquals(1, characterDecodeSampleSize(384, 384, WIDGET_SPRITE_MAX_EDGE))
        assertEquals(1, characterDecodeSampleSize(432, 432, WIDGET_SPRITE_MAX_EDGE))
        assertEquals(1, characterDecodeSampleSize(432, 432, WIDGET_TILE_MAX_EDGE))
        assertEquals(1, characterDecodeSampleSize(432, 432, FLOATING_PET_MAX_EDGE))
        assertEquals(1, characterDecodeSampleSize(512, 512, WIDGET_SPRITE_MAX_EDGE))

        // Larger assets downsample cleanly within bounds (and always <= 1024 for characterFaceComposite).
        assertEquals(2, characterDecodeSampleSize(1024, 1024, WIDGET_SPRITE_MAX_EDGE))
        assertEquals(4, characterDecodeSampleSize(1024, 1024, WIDGET_TILE_MAX_EDGE))
        assertEquals(4, characterDecodeSampleSize(1024, 1536, WIDGET_SPRITE_MAX_EDGE))
        assertEquals(4, characterDecodeSampleSize(2048, 2048, WIDGET_SPRITE_MAX_EDGE))
        assertEquals(4, characterDecodeSampleSize(2172, 724, WIDGET_CARD_MAX_EDGE))
        assertEquals(8, characterDecodeSampleSize(4096, 4096, WIDGET_SPRITE_MAX_EDGE))
    }
}
