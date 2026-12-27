package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class CharacterAssetManagementTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

    private fun bytes(seed: String) = "synthetic-png-bytes-$seed".toByteArray()

    private fun builtinDraft(): CharacterDraft {
        val pose1 = bytes("builtin-pose-1")
        val pose2 = bytes("builtin-pose-2")
        val expr1 = bytes("builtin-expr-1")
        val h1 = characterSha(pose1)
        val h2 = characterSha(pose2)
        val h3 = characterSha(expr1)
        val anchor = CharacterFaceAnchor("zhixu", 0.2f, 0.1f, 0.4f, 0.3f)
        val assets = listOf(
            CharacterAsset("builtin-neutral", CharacterAssetKind.POSE, "neutral", h1, 128, 128, "calm", faceAnchor = anchor, colorModel = BuiltinCharacter.COLOR_MODEL),
            CharacterAsset("builtin-wave", CharacterAssetKind.POSE, "wave", h2, 128, 128, "smile", faceAnchor = anchor, colorModel = BuiltinCharacter.COLOR_MODEL),
            CharacterAsset("builtin-smile", CharacterAssetKind.EXPRESSION, "smile", h3, 128, 128, "smile", faceAnchor = anchor, colorModel = BuiltinCharacter.COLOR_MODEL),
        )
        return CharacterDraft(
            pack = CharacterPack(sha256 = h1, width = 128, height = 128),
            interactions = CharacterInteractions(),
            png = pose1,
            presentation = CharacterPresentation(
                assets = assets,
                widgetAssetId = "builtin-neutral",
                widgetExpressionId = "builtin-smile",
            ),
            assets = mapOf(h1 to pose1, h2 to pose2, h3 to expr1),
        )
    }

    @Test fun singleAssetDeleteReanchorsSelectionAndPrunesOrphanPng() {
        val store = CharacterStore(folder.root, owner)
        val installed = store.install(builtinDraft(), 0)
        val h1 = installed.presentation.assets.first { it.id == "builtin-neutral" }.sha256
        val h2 = installed.presentation.assets.first { it.id == "builtin-wave" }.sha256
        val ownerDir = File(File(folder.root, "orbis-characters"), owner)
        assertTrue(File(ownerDir, "$h1.png").isFile)

        // Delete currently active pose -> should re-anchor widgetAssetId & pack to builtin-wave and prune h1.png
        val after = store.removeAsset("builtin-neutral", installed.revision)
        assertEquals(installed.revision + 1, after.revision)
        assertEquals(listOf("builtin-wave", "builtin-smile"), after.presentation.assets.map { it.id })
        assertEquals("builtin-wave", after.presentation.widgetAssetId)
        assertEquals("builtin-smile", after.presentation.widgetExpressionId)
        assertEquals(h2, after.pack?.sha256)
        assertFalse(File(ownerDir, "$h1.png").exists())
        assertTrue(File(ownerDir, "$h2.png").isFile)

        // Stale revision rejected
        assertThrows(IllegalArgumentException::class.java) {
            store.removeAsset("builtin-wave", installed.revision)
        }
    }

    @Test fun clearBuiltinRemovesOnlyZhixuKeepsCustomAndSuppressesAutoReinstall() {
        val store = CharacterStore(folder.root, owner)
        val base = store.install(builtinDraft(), 0)
        val customPose = bytes("custom-pose")
        val customCard = bytes("custom-card")
        val hp = characterSha(customPose)
        val hc = characterSha(customCard)
        val withCustom = store.install(
            CharacterDraft(
                pack = requireNotNull(base.pack),
                interactions = base.interactions,
                png = store.imageBytes(requireNotNull(base.pack)),
                presentation = base.presentation.copy(
                    assets = base.presentation.assets + listOf(
                        CharacterAsset("custom_pose_1", CharacterAssetKind.POSE, "pose-hug", hp, 200, 200, "smile", label = "张手抱抱"),
                        CharacterAsset("custom_card_1", CharacterAssetKind.CARD, "custom_card_1", hc, 300, 200),
                    ),
                    card = "custom_card_1",
                    greeting = "保留我的短句",
                ),
                assets = mapOf(hp to customPose, hc to customCard),
            ),
            base.revision,
        )

        val cleared = store.clearBuiltinAssets(withCustom.revision)
        assertEquals(listOf("custom_pose_1", "custom_card_1"), cleared.presentation.assets.map { it.id })
        assertEquals("custom_pose_1", cleared.presentation.widgetAssetId)
        assertNull(cleared.presentation.widgetExpressionId)
        assertEquals("custom_card_1", cleared.presentation.card)
        assertEquals("保留我的短句", cleared.presentation.greeting)
        assertEquals(hp, cleared.pack?.sha256)
        assertTrue(cleared.presentation.builtinDefaultSuppressed)

        // Even after deleting the last custom pose & card, installDefaultIfEmpty MUST NOT resurrect Zhixu
        val afterPose = store.removeAsset("custom_pose_1", cleared.revision)
        val afterAll = store.removeAsset("custom_card_1", afterPose.revision)
        assertTrue(afterAll.presentation.assets.isEmpty())
        assertNull(afterAll.pack)
        assertEquals("cloud-blue", afterAll.presentation.card)
        assertTrue(afterAll.presentation.builtinDefaultSuppressed)
        assertEquals(afterAll, store.installDefaultIfEmpty { error("suppressed builtin must not auto-install") })

        // Explicit reinstall of builtin clears suppression flag
        val restored = store.install(builtinDraft(), afterAll.revision)
        assertFalse(restored.presentation.builtinDefaultSuppressed)
        assertEquals(3, restored.presentation.assets.size)
    }

    @Test fun clearBuiltinPreservesNonEmptyInteractionLinesWithoutValidationError() {
        val store = CharacterStore(folder.root, owner)
        val d = builtinDraft().copy(
            interactions = CharacterInteractions(lines = mapOf("head" to listOf("摸摸头"))),
        )
        val installed = store.install(d, 0)
        val cleared = store.clearBuiltinAssets(installed.revision)
        assertTrue(cleared.presentation.assets.isEmpty())
        assertNotNull(cleared.pack)
        assertEquals(listOf("摸摸头"), cleared.interactions.lines["head"])
        assertTrue(cleared.presentation.builtinDefaultSuppressed)
    }

    @Test fun posePresetsCustomLabelAndEmotionUpdateAreValidatedAndExportSafe() {
        // Every preset pose tag must pass validatePresentation
        val png = bytes("preset-check")
        val h = characterSha(png)
        val presetAssets = characterPosePresets.mapIndexed { idx, (tag, label) ->
            val asset = CharacterAsset("p_$idx", CharacterAssetKind.POSE, tag, h, 100, 100, "calm")
            assertEquals(label, asset.displayLabel())
            asset
        }
        validatePresentation(CharacterPresentation(assets = presetAssets))
        assertEquals("pose-wave", normalizePosePresetTag("wave"))
        assertEquals("pose-arms", normalizePosePresetTag("fold"))
        assertEquals("pose-cup", normalizePosePresetTag("mug"))

        val store = CharacterStore(folder.root, owner)
        val installed = store.install(builtinDraft(), 0)
        val updated = store.updateAssetMeta(
            assetId = "builtin-neutral",
            tag = "pose-hug",
            label = "端咖啡",
            emotion = "shy",
            expectedRevision = installed.revision,
        )
        val edited = updated.presentation.assets.first { it.id == "builtin-neutral" }
        assertEquals("pose-hug", edited.tag)
        assertEquals("端咖啡", edited.label)
        assertEquals("端咖啡", edited.displayLabel())
        assertEquals("shy", edited.emotion)

        // Clearing custom label falls back to preset tag display label
        val clearedLabel = store.updateAssetMeta(
            assetId = "builtin-neutral",
            clearLabel = true,
            expectedRevision = updated.revision,
        )
        assertEquals("张手抱抱", clearedLabel.presentation.assets.first { it.id == "builtin-neutral" }.displayLabel())

        // Invalid label (>16 chars or control chars) rejected
        assertThrows(IllegalArgumentException::class.java) {
            store.updateAssetMeta("builtin-neutral", label = "一二三四五六七八九十十一十二十三十四", expectedRevision = clearedLabel.revision)
        }

        // Export strips builtinDefaultSuppressed flag cleanly
        val out = ByteArrayOutputStream()
        store.export(out, includeLines = false)
        val imported = CharacterArchive.read(out.toByteArray().inputStream())
        assertFalse(requireNotNull(imported.presentation).builtinDefaultSuppressed)
    }
}
