package me.rerere.rikkahub.data.orbis.character

import me.rerere.rikkahub.data.orbis.workshop.WIDGET_KIT_VARIANTS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class WorkshopWidgetKitBridgeTest {
    private fun fakePng(seed: Int): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        (seed and 0xFF).toByte(),
        ((seed ushr 8) and 0xFF).toByte(),
        0x42,
        0x24,
    )

    private fun decoded(
        label: String,
        seed: Int,
        kindOverride: CharacterAssetKind? = null,
        emotionOverride: String? = null,
    ): WorkshopDecodedWidgetImage {
        val bytes = fakePng(seed)
        return WorkshopDecodedWidgetImage(
            label = label,
            png = bytes,
            sha256 = characterSha(bytes),
            width = 512,
            height = 512,
            kindOverride = kindOverride,
            emotionOverride = emotionOverride,
        )
    }

    @Test
    fun `all 14 WIDGET_KIT_VARIANTS classify into valid poses and expressions and arbitrary labels fall back cleanly`() {
        val mappings = WIDGET_KIT_VARIANTS.map { (label, _) -> classifyWorkshopWidgetAsset(label) }
        assertEquals(7, mappings.count { it.kind == CharacterAssetKind.POSE })
        assertEquals(7, mappings.count { it.kind == CharacterAssetKind.EXPRESSION })
        assertTrue(mappings.all { it.emotion in characterEmotions })
        assertEquals("pose-neutral", classifyWorkshopWidgetAsset("pose-neutral").tag)
        assertEquals("shy", classifyWorkshopWidgetAsset("expression-shy").emotion)

        val fallback = classifyWorkshopWidgetAsset("自定义中文单张图 #1")
        assertEquals(CharacterAssetKind.POSE, fallback.kind)
        assertEquals("workshop-pose", fallback.tag)
        assertEquals("calm", fallback.emotion)
    }

    @Test
    fun `partial-then-full workshop kit install is idempotent, preserves preferences, and round-trips through CharacterArchive`() {
        val tempDir = Files.createTempDirectory("workshop-widget-bridge").toFile()
        try {
            val owner = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
            val store = CharacterStore(tempDir, owner)
            // Pre-configure local preferences before any portrait/assets exist
            store.save(
                CharacterProfile(
                    presentation = CharacterPresentation(
                        greeting = "今天也辛苦啦",
                        todayNote = "记得多喝温水",
                        todayNoteDate = "2026-12-23",
                        showTodayNoteOnWidget = true,
                        widgetTouchBodyEnabled = true,
                        widgetUnlockRefreshEnabled = true,
                        card = WIDGET_CARD_FROSTED_LIGHT,
                        widgetCardAlpha = 0.7f,
                        widgetTextColor = "#FFFFFF",
                    ),
                ),
                expectedRevision = 0,
            )

            // Phase 1: user installs first 6 sprites from an interrupted half-completed workshop kit
            val all14 = WIDGET_KIT_VARIANTS.mapIndexed { idx, (label, _) -> decoded(label, seed = idx + 1) }
            val current1 = store.read()
            val plan1 = planWorkshopWidgetInstall(
                current = current1,
                existingPortraitBytes = null,
                existingAssetByteSizes = emptyMap(),
                incoming = all14.take(6),
            )
            assertEquals(6, plan1.addedCount)
            assertEquals(0, plan1.skippedDuplicateCount)
            assertEquals(6, plan1.addedPosesCount)
            assertEquals(0, plan1.addedExpressionsCount)
            assertNotNull(plan1.draft)
            val after1 = store.install(plan1.draft!!, current1.revision)
            assertEquals(6, after1.presentation.assets.size)
            assertEquals("pose-neutral", after1.presentation.assets.first { it.id == after1.presentation.widgetAssetId }.tag)

            // Phase 2: user finishes all 14 and taps 1-tap install again -> deduplicates first 6, adds remaining 8
            val portraitBytes = store.imageBytes(after1.pack!!)
            val existingSizes = after1.presentation.assets.distinctBy { it.sha256 }.associate { a ->
                a.sha256 to store.assetBytes(a).size.toLong()
            }
            val plan2 = planWorkshopWidgetInstall(
                current = after1,
                existingPortraitBytes = portraitBytes,
                existingAssetByteSizes = existingSizes,
                incoming = all14,
            )
            assertEquals(8, plan2.addedCount)
            assertEquals(6, plan2.skippedDuplicateCount)
            assertEquals(1, plan2.addedPosesCount)
            assertEquals(7, plan2.addedExpressionsCount)
            val after2 = store.install(plan2.draft!!, after1.revision)
            assertEquals(14, after2.presentation.assets.size)
            // All local preferences preserved intact
            assertEquals("今天也辛苦啦", after2.presentation.greeting)
            assertEquals("记得多喝温水", after2.presentation.todayNote)
            assertTrue(after2.presentation.showTodayNoteOnWidget)
            assertTrue(after2.presentation.widgetTouchBodyEnabled)
            assertTrue(after2.presentation.widgetUnlockRefreshEnabled)
            assertEquals(WIDGET_CARD_FROSTED_LIGHT, after2.presentation.card)
            assertEquals("#FFFFFF", after2.presentation.widgetTextColor)

            // Phase 3: third tap with same 14 -> clean no-op
            val plan3 = planWorkshopWidgetInstall(
                current = after2,
                existingPortraitBytes = portraitBytes,
                existingAssetByteSizes = after2.presentation.assets.associate { it.sha256 to store.assetBytes(it).size.toLong() },
                incoming = all14,
            )
            assertEquals(0, plan3.addedCount)
            assertEquals(14, plan3.skippedDuplicateCount)
            assertNull(plan3.draft)

            // Phase 4: exporting via CharacterStore produces a valid standard character pack ZIP
            val zipOut = ByteArrayOutputStream()
            store.export(zipOut, includeLines = false)
            val reimported = CharacterArchive.read(ByteArrayInputStream(zipOut.toByteArray()))
            assertEquals(14, reimported.presentation?.assets?.size)
            assertEquals(after2.pack!!.sha256, reimported.pack.sha256)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `enforces 64-asset cap and 128 MiB export cap fail-closed`() {
        val portrait = fakePng(999)
        val portraitSha = characterSha(portrait)
        val fullAssets = (1..64).map { idx ->
            val b = fakePng(idx)
            CharacterAsset(
                id = "asset_$idx",
                kind = CharacterAssetKind.POSE,
                tag = "pose-custom",
                sha256 = characterSha(b),
                width = 64,
                height = 64,
                emotion = "calm",
            )
        }
        val fullProfile = CharacterProfile(
            pack = CharacterPack(sha256 = portraitSha, width = 64, height = 64),
            presentation = CharacterPresentation(assets = fullAssets, widgetAssetId = "asset_1"),
        )
        val capErr = assertThrows(IllegalArgumentException::class.java) {
            planWorkshopWidgetInstall(
                current = fullProfile,
                existingPortraitBytes = portrait,
                existingAssetByteSizes = fullAssets.associate { it.sha256 to 12L },
                incoming = listOf(decoded("pose-wave", seed = 777)),
            )
        }
        assertEquals("character_assets_full", capErr.message)

        // Size cap check
        val smallProfile = CharacterProfile(
            pack = CharacterPack(sha256 = portraitSha, width = 64, height = 64),
            presentation = CharacterPresentation(assets = fullAssets.take(1), widgetAssetId = "asset_1"),
        )
        val sizeErr = assertThrows(IllegalArgumentException::class.java) {
            planWorkshopWidgetInstall(
                current = smallProfile,
                existingPortraitBytes = portrait,
                existingAssetByteSizes = mapOf(fullAssets.first().sha256 to CharacterArchive.TOTAL_BYTES),
                incoming = listOf(decoded("pose-wave", seed = 888)),
            )
        }
        assertEquals("character_too_large", sizeErr.message)
    }
}
