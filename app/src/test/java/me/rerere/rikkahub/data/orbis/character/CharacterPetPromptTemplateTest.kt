package me.rerere.rikkahub.data.orbis.character

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CharacterPetPromptTemplateTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakePng(seed: Int): ByteArray {
        val header = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val payload = "orbis-pet-prompt-fixture-$seed".toByteArray(Charsets.UTF_8)
        return header + payload
    }

    private fun buildZipFromPromptSpec(mode: OrbisPetPromptMode, title: String): ByteArray {
        val specs = OrbisPetPromptTemplate.posesFor(mode)
        val bytesById = linkedMapOf<String, ByteArray>()
        val shaById = linkedMapOf<String, String>()
        specs.forEachIndexed { index, spec ->
            if (spec.reusePngOfId == null) {
                val png = fakePng(index + 1)
                bytesById[spec.id] = png
                shaById[spec.id] = characterSha(png)
            }
        }
        specs.forEach { spec ->
            spec.reusePngOfId?.let { ref ->
                shaById[spec.id] = requireNotNull(shaById[ref])
            }
        }

        val portraitBytes = requireNotNull(bytesById["pose-neutral"])
        val portraitSha = requireNotNull(shaById["pose-neutral"])

        val manifestJson = buildJsonObject {
            put("format", OrbisPetPromptTemplate.PACK_FORMAT)
            put("title", title)
            put("image", "portrait.png")
            put("sha256", portraitSha)
            put("width", OrbisPetPromptTemplate.CANVAS_EDGE_PX)
            put("height", OrbisPetPromptTemplate.CANVAS_EDGE_PX)
            put("regions", buildJsonArray {
                add(buildJsonObject {
                    put("id", "head"); put("label", "头部")
                    put("x", 0.18f); put("y", 0.02f); put("width", 0.66f); put("height", 0.48f)
                })
                add(buildJsonObject {
                    put("id", "shoulder"); put("label", "肩部")
                    put("x", 0.20f); put("y", 0.52f); put("width", 0.60f); put("height", 0.20f)
                })
                add(buildJsonObject {
                    put("id", "hand"); put("label", "手部")
                    put("x", 0.30f); put("y", 0.82f); put("width", 0.42f); put("height", 0.14f)
                })
            })
        }.toString()

        val presentationJson = buildJsonObject {
            put("assets", JsonArray(specs.map { spec ->
                buildJsonObject {
                    put("id", spec.id)
                    put("kind", "POSE")
                    put("tag", spec.tag)
                    put("label", spec.label)
                    put("emotion", spec.emotion)
                    put("sha256", requireNotNull(shaById[spec.id]))
                    put("width", OrbisPetPromptTemplate.CANVAS_EDGE_PX)
                    put("height", OrbisPetPromptTemplate.CANVAS_EDGE_PX)
                }
            }))
            put("widgetAssetId", "pose-neutral")
            put("card", "transparent")
        }.toString()

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val entries = linkedMapOf(
                "manifest.json" to manifestJson.toByteArray(Charsets.UTF_8),
                "portrait.png" to portraitBytes,
                "presentation.json" to presentationJson.toByteArray(Charsets.UTF_8),
            )
            bytesById.values.forEach { png ->
                entries["asset-${characterSha(png)}.png"] = png
            }
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun full16PoseSpecCoversAllAmbientDragPosesAndValidConstraints() {
        val specs = OrbisPetPromptTemplate.posesFor(OrbisPetPromptMode.FULL_16_POSES)
        assertEquals(16, specs.size)
        assertEquals(15, OrbisPetPromptTemplate.uniqueImageCount(OrbisPetPromptMode.FULL_16_POSES))
        assertEquals(specs.size, specs.map { it.id }.distinct().size)
        assertEquals(specs.size, specs.map { it.tag }.distinct().size)

        val expectedAmbientTags = DragPose.entries.filter { it.isAmbient }.map { it.tag }.toSet()
        val actualAmbientTags = OrbisPetPromptTemplate.ambientPoses.map { it.tag }.toSet()
        assertEquals(expectedAmbientTags, actualAmbientTags)

        specs.forEach { spec ->
            assertTrue("invalid emotion ${spec.emotion}", spec.emotion in characterEmotions)
            assertTrue("invalid label ${spec.label}", CharacterRules.text(spec.label, 16, blank = false))
        }
    }

    @Test
    fun full16PoseZipBuiltFromPromptSpecPassesRealArchiveAndWardrobe() {
        val zipBytes = buildZipFromPromptSpec(OrbisPetPromptMode.FULL_16_POSES, "桑弥 · 黑衬衫")
        val draft = CharacterArchive.read(zipBytes.inputStream())
        assertTrue(draft.isWidgetGallery())
        val presentation = requireNotNull(draft.presentation)
        assertTrue(presentation.hasAmbientArt)
        assertEquals(
            listOf("pose-neutral", "pose-wave", "pose-smile", "pose-cup"),
            presentation.selectableSprites().map { it.id },
        )
        val dragMap = presentation.dragAssets(System.currentTimeMillis())
        val expectedAmbient = DragPose.entries.filter { it.isAmbient }.toSet()
        assertEquals(expectedAmbient, dragMap.keys)

        val owner = "11111111-2222-3333-4444-555555555555"
        val base = tempFolder.newFolder("pet-prompt-full")
        val store = CharacterStore(base, owner)
        val wardrobe = CharacterWardrobeStore(base, owner)
        val result = wardrobe.importGalleryToWardrobe(
            store = store,
            draft = draft,
            expectedRevision = store.read().revision,
            activate = true,
        )
        assertEquals(listOf("桑弥 · 黑衬衫"), result.importedNames)
        assertTrue(result.profile.presentation.hasAmbientArt)
    }

    @Test
    fun quick4PoseZipBuiltFromPromptSpecPassesRealArchiveAndWardrobe() {
        val zipBytes = buildZipFromPromptSpec(OrbisPetPromptMode.QUICK_4_POSES, "速成小宠")
        val draft = CharacterArchive.read(zipBytes.inputStream())
        assertTrue(draft.isWidgetGallery())
        val presentation = requireNotNull(draft.presentation)
        assertFalse(presentation.hasAmbientArt)
        assertEquals(4, presentation.selectableSprites().size)

        val owner = "22222222-3333-4444-5555-666666666666"
        val base = tempFolder.newFolder("pet-prompt-quick")
        val store = CharacterStore(base, owner)
        val wardrobe = CharacterWardrobeStore(base, owner)
        val result = wardrobe.importGalleryToWardrobe(
            store = store,
            draft = draft,
            expectedRevision = store.read().revision,
            activate = true,
        )
        assertEquals(listOf("速成小宠"), result.importedNames)
        assertEquals(4, result.profile.presentation.assets.size)
    }

    @Test
    fun embeddedJsonTemplatesInsidePromptDecodeStrictlyWithUnknownKeysForbidden() {
        val trickyName = "桑弥\"黑衬衫\"\\小渡鸦\n\t超长标题需要截断测试超过二十四个字符"
        val prompt = OrbisPetPromptTemplate.buildPrompt(
            characterName = trickyName,
            appearanceNotes = "黑发黑衬衫、微笑时抱着一只小渡鸦",
            mode = OrbisPetPromptMode.FULL_16_POSES,
        )

        assertTrue(prompt.contains("ignoreUnknownKeys = false"))
        assertTrue(prompt.contains("左边缘"))
        assertTrue(prompt.contains("逐张独立生成"))
        assertTrue(prompt.contains("以下 18 个文件"))
        assertTrue(prompt.contains("黑发黑衬衫、微笑时抱着一只小渡鸦"))

        val jsonBlocks = Regex("```json\\s*(.*?)\\s*```", setOf(RegexOption.DOT_MATCHES_ALL))
            .findAll(prompt)
            .map { it.groupValues[1] }
            .toList()
        assertEquals(2, jsonBlocks.size)

        val sampleSha = "a".repeat(64)
        val manifestRaw = jsonBlocks[0].replace(Regex("<[^>]+>"), sampleSha)
        val presentationRaw = jsonBlocks[1].replace(Regex("<[^>]+>"), sampleSha)

        val decodedPack = CharacterStore.json.decodeFromString<CharacterPack>(manifestRaw)
        val decodedPresentation = CharacterStore.json.decodeFromString<CharacterPresentation>(presentationRaw)

        CharacterRules.validate(decodedPack)
        validatePresentation(decodedPresentation)
        assertTrue(decodedPack.title.length <= CharacterWardrobeStore.MAX_NAME_CHARS)
        assertEquals("pose-neutral", decodedPresentation.widgetAssetId)
        assertEquals("transparent", decodedPresentation.card)
    }

    @Test
    fun quickModePromptReports7ZipEntriesAnd4UniquePngs() {
        val prompt = OrbisPetPromptTemplate.buildPrompt(mode = OrbisPetPromptMode.QUICK_4_POSES)
        assertTrue(prompt.contains("以下 7 个文件"))
        assertTrue(prompt.contains("共 4 条索引 / 4 张独立 PNG"))
        assertFalse(prompt.contains("pose-side-blink"))
    }
}
