package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CharacterColorModelAndWardrobeConsistencyTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    private fun fakePng(seed: String) = "synthetic-png-$seed".toByteArray()

    private fun pose(id: String, tag: String, bytes: ByteArray, emotion: String = "calm", colorModel: String? = null) =
        CharacterAsset(id, CharacterAssetKind.POSE, tag, characterSha(bytes), 432, 432, emotion = emotion, colorModel = colorModel)

    @Test fun axuRegionTableCoversAll16TagsAndPrioritizesEyesOverHair() {
        val expectedTags = setOf(
            "pose-stand", "pose-pet-wave", "pose-lift-a", "pose-rest",
            "pose-side", "pose-top", "pose-top-wave", "pose-pet-mug",
            "pose-doze", "pose-pet-smile", "pose-stand-blink", "pose-side-blink",
            "pose-rest-blink", "pose-pet-neutral", "pose-lift-b", "pose-lift-c",
        )
        assertEquals(expectedTags, axuColorRegions.keys)

        // Eye centers return region 2 even though they lie inside the upper hair rect.
        assertEquals(2, axuCharacterColorRegion("pose-stand", 0.4375f, 0.3984375f))
        assertEquals(2, axuCharacterColorRegion("pose-stand", 0.58984375f, 0.390625f))
        assertEquals(2, axuCharacterColorRegion("pose-rest", 0.41015625f, 0.66015625f))
        assertEquals(2, axuCharacterColorRegion("pose-side", 0.109375f, 0.51953125f))
        assertEquals(2, axuCharacterColorRegion("pose-top", 0.40234375f, 0.3046875f))

        // Upper hair returns region 1; lower body/shoes remain 0.
        assertEquals(1, axuCharacterColorRegion("pose-stand", 0.5f, 0.2f))
        assertEquals(0, axuCharacterColorRegion("pose-stand", 0.5f, 0.85f))

        // Blink / smile / doze poses have no eye ellipses, only hair.
        assertEquals(1, axuCharacterColorRegion("pose-doze", 0.41f, 0.65f))
        assertEquals(1, axuCharacterColorRegion("pose-stand-blink", 0.4375f, 0.3984375f))

        // Unknown tags and out-of-bounds return 0 safely.
        assertEquals(0, axuCharacterColorRegion("pose-unknown", 0.5f, 0.2f))
        assertEquals(0, axuCharacterColorRegion("pose-stand", Float.NaN, 0.2f))
    }

    @Test fun axuBlueOnlyPreservesWarmSkinAndChromaDistinguishesBlueHairFromGreenEyes() {
        assertTrue(isAxuRecolorableBlue(220f, 0.45f))
        assertTrue(isAxuRecolorableBlue(198f, 0.14f))
        assertTrue(isAxuRecolorableBlue(249f, 0.30f))
        // Warm skin / blush / neutral gray must NOT match orbis-axu-v1.
        assertFalse(isAxuRecolorableBlue(18f, 0.45f))
        assertFalse(isAxuRecolorableBlue(350f, 0.50f))
        assertFalse(isAxuRecolorableBlue(220f, 0.10f))

        assertEquals(1, chromaColorRegion(220f, 0.40f))
        assertEquals(2, chromaColorRegion(140f, 0.45f))
        assertEquals(0, chromaColorRegion(20f, 0.50f))
        assertEquals(0, chromaColorRegion(140f, 0.10f))
    }

    @Test fun presentationValidatesAllThreeColorModelsAndRejectsUnknown() {
        val bytes = fakePng("color-model")
        for (model in listOf(BuiltinCharacter.COLOR_MODEL, BuiltinCharacter.COLOR_MODEL_AXU, BuiltinCharacter.COLOR_MODEL_CHROMA, null)) {
            validatePresentation(CharacterPresentation(assets = listOf(pose("p1", "pose-stand", bytes, colorModel = model))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatePresentation(CharacterPresentation(assets = listOf(pose("p1", "pose-stand", bytes, colorModel = "orbis-unknown-v9"))))
        }
    }

    @Test fun expressionlessPackPetTapFallsBackToCyclingPoseAndSurvivesPolicy() {
        val b1 = fakePng("wave")
        val b2 = fakePng("mug")
        val b3 = fakePng("smile")
        val p1 = pose("pet_wave", "pose-pet-wave", b1, emotion = "calm")
        val p2 = pose("pet_mug", "pose-pet-mug", b2, emotion = "calm")
        val p3 = pose("pet_smile", "pose-pet-smile", b3, emotion = "smile")
        val pres = CharacterPresentation(assets = listOf(p1, p2, p3), widgetAssetId = p1.id)

        // Strict cycle(EXPRESSION) stays unchanged (existing contract), whereas cycleFromPetTap switches POSE.
        assertEquals(pres, pres.cycle(CharacterAssetKind.EXPRESSION, 100L))
        val tapped = pres.cycleFromPetTap(CharacterAssetKind.EXPRESSION, 100L)
        assertEquals(p2.id, tapped.widgetAssetId)

        // When an old assistant has an active expressionPolicy restricting emotions (e.g. calm only),
        // cycleFromPetTap on an expressionless pack still cycles only policy-allowed poses and skips disallowed ones.
        val restricted = pres.copy(expressionPolicy = CharacterExpressionPolicy(listOf("calm"), 10_000L))
        val step1 = restricted.cycleFromPetTap(CharacterAssetKind.EXPRESSION, 100L)
        assertEquals(p2.id, step1.widgetAssetId)
        val step2 = step1.cycleFromPetTap(CharacterAssetKind.EXPRESSION, 100L)
        assertEquals(p1.id, step2.widgetAssetId)
    }

    @Test fun wardrobeActiveOutfitReconcilesAfterRestoreOrFullReplaceWithoutClobbering() {
        val store = CharacterStore(folder.root, owner)
        val wardrobe = CharacterWardrobeStore(folder.root, owner)

        val aBytes = fakePng("outfit-a")
        val bBytes = fakePng("outfit-b")
        val cBytes = fakePng("restored-c")
        val aPose = pose("a1", "pose-stand", aBytes)
        val bPose = pose("b1", "pose-stand", bBytes)
        val cPose = pose("c1", "pose-stand", cBytes)

        val draftA = CharacterDraft(
            CharacterPack(title = "知序", sha256 = aPose.sha256, width = 432, height = 432),
            CharacterInteractions(), aBytes, CharacterPresentation(assets = listOf(aPose)), mapOf(aPose.sha256 to aBytes),
        )
        val draftB = CharacterDraft(
            CharacterPack(title = "枫邮", sha256 = bPose.sha256, width = 432, height = 432),
            CharacterInteractions(), bBytes, CharacterPresentation(assets = listOf(bPose)), mapOf(bPose.sha256 to bBytes),
        )
        val draftC = CharacterDraft(
            CharacterPack(title = "旧备份角色", sha256 = cPose.sha256, width = 432, height = 432),
            CharacterInteractions(), cBytes, CharacterPresentation(assets = listOf(cPose)), mapOf(cPose.sha256 to cBytes),
        )

        val first = wardrobe.importGalleryToWardrobe(store, draftA, 0L, outfitName = "知序", activate = true)
        val second = wardrobe.importGalleryToWardrobe(store, draftB, first.profile.revision, outfitName = "枫邮", activate = true)
        val outfitAId = second.wardrobe.outfits.first { it.name == "知序" }.id
        val outfitBId = second.wardrobe.outfits.first { it.name == "枫邮" }.id
        assertEquals(outfitBId, second.wardrobe.resolvedActiveOutfitId(second.profile))

        // Simulate backup restore or full-pack install replacing profile.json with unrelated character C.
        val replacedProfile = store.install(draftC, second.profile.revision)
        assertNull(wardrobe.read().resolvedActiveOutfitId(replacedProfile))

        // Switching to outfit A must NOT overwrite outfit B with unrelated character C!
        val (_, afterSwitch) = wardrobe.activateOutfit(store, outfitAId, replacedProfile.revision)
        assertEquals(outfitAId, afterSwitch.activeOutfitId)
        val outfitBAfter = afterSwitch.outfits.first { it.id == outfitBId }
        assertEquals(listOf(bPose.sha256), outfitBAfter.assets.map { it.sha256 })

        // Reconciling against a profile restored back to B automatically detects B as active.
        val restoredB = store.installWidgetGallery(draftB, store.read().revision)
        assertEquals(outfitBId, afterSwitch.resolvedActiveOutfitId(restoredB))

        // clearActiveSelection clears activeOutfitId without deleting saved outfits.
        val cleared = wardrobe.clearActiveSelection()
        assertNull(cleared.activeOutfitId)
        assertEquals(2, cleared.outfits.size)
    }
}
