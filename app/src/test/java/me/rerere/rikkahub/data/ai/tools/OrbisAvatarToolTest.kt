package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.protectedAppearancePaths
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.orbis.avatar.AvatarCroppedResult
import me.rerere.rikkahub.data.orbis.avatar.AvatarDetectedFace
import me.rerere.rikkahub.data.orbis.avatar.AvatarGridInspectResult
import me.rerere.rikkahub.data.orbis.avatar.AvatarNormalizedBox
import me.rerere.rikkahub.data.orbis.avatar.computeSquareCropPixels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OrbisAvatarToolTest {

    private class FakeAvatarBackend(
        var allowSelf: Boolean = false,
        var allowHuman: Boolean = false,
        var aiAvatar: Avatar = Avatar.Emoji("🌙"),
        var customUserAvatar: Avatar? = null,
        var prevAiAvatar: Avatar? = null,
        var prevUserAvatar: Avatar? = null,
        var useAssistantAvatar: Boolean = false,
    ) : OrbisAvatarBackend {
        val photos = mutableMapOf("p1" to ("img1" to byteArrayOf(1, 2, 3, 4)))
        val previews = mutableMapOf<String, ByteArray>()
        var nextPreviewSeq = 1
        val appliedCalls = mutableListOf<Pair<String, ByteArray>>()

        override suspend fun readStatus(includePreviews: Boolean): AvatarStatusSnapshot = AvatarStatusSnapshot(
            assistantName = "阿止",
            assistantAvatar = aiAvatar,
            useAssistantAvatar = useAssistantAvatar,
            userNickname = "昕昕",
            globalUserAvatar = Avatar.Emoji("🌸"),
            customUserAvatar = customUserAvatar,
            allowSelfChange = allowSelf,
            allowHumanChange = allowHuman,
            hasPreviousAssistantAvatar = prevAiAvatar != null,
            hasPreviousCustomUserAvatar = prevUserAvatar != null,
            aiPreviewJpeg = if (includePreviews) byteArrayOf(10, 11) else null,
            humanPreviewJpeg = if (includePreviews) byteArrayOf(20, 21) else null,
        )

        override suspend fun loadPhotoWallImage(photoId: String?, imageId: String?): Pair<String, ByteArray> {
            val match = when {
                photoId != null -> photos[photoId]
                imageId != null -> photos.values.firstOrNull { it.first == imageId }
                else -> null
            } ?: error("avatar_photo_not_found")
            return match
        }

        override suspend fun renderInspectGrid(bytes: ByteArray): AvatarGridInspectResult = AvatarGridInspectResult(
            width = 1600,
            height = 900,
            previewJpeg = byteArrayOf(30, 31, 32),
            detectedFaces = listOf(
                AvatarDetectedFace(0.15, 0.12, 0.38, 0.56, 0.78f),
                AvatarDetectedFace(0.60, 0.10, 0.84, 0.54, 0.81f),
            ),
        )

        override suspend fun cropSquare(bytes: ByteArray, box: AvatarNormalizedBox?): AvatarCroppedResult {
            val crop = computeSquareCropPixels(1600, 900, box)
            return AvatarCroppedResult(
                sourceWidth = 1600,
                sourceHeight = 900,
                crop = crop,
                avatarJpeg = byteArrayOf(40, 41, crop.left.toByte(), crop.top.toByte()),
                previewCardJpeg = byteArrayOf(50, 51, 52),
            )
        }

        override suspend fun savePreviewTemp(avatarJpeg: ByteArray): String {
            val id = "avp_%016x".format(nextPreviewSeq++)
            previews[id] = avatarJpeg
            return id
        }

        override suspend fun readPreviewTemp(previewId: String): ByteArray? = previews[previewId]

        override suspend fun renderAppliedPreviewCard(avatarJpeg: ByteArray, label: String): ByteArray =
            byteArrayOf(60, 61, 62)

        override suspend fun applyAvatar(target: String, avatarJpeg: ByteArray): AvatarApplyResult {
            if (target == "ai" && !allowSelf) error("avatar_permission_denied_self")
            if (target == "human" && !allowHuman) error("avatar_permission_denied_human")
            appliedCalls.add(target to avatarJpeg)
            if (target == "ai") {
                prevAiAvatar = aiAvatar
                aiAvatar = Avatar.Image("file:///fake/ai.jpg")
                useAssistantAvatar = true
            } else {
                prevUserAvatar = customUserAvatar
                customUserAvatar = Avatar.Image("file:///fake/human.jpg")
            }
            return AvatarApplyResult(
                target = target,
                applied = true,
                scope = if (target == "ai") "assistant_self" else "assistant_human_override",
                useAssistantAvatarEnabled = true,
            )
        }
    }

    private fun parseJson(parts: List<UIMessagePart>): JsonObject {
        val text = parts.filterIsInstance<UIMessagePart.Text>().single().text
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `computeSquareCropPixels centers default and expands rectangular boxes cleanly`() {
        val landscapeCenter = computeSquareCropPixels(1600, 900, null)
        assertEquals(350, landscapeCenter.left)
        assertEquals(0, landscapeCenter.top)
        assertEquals(900, landscapeCenter.size)

        val portraitCenter = computeSquareCropPixels(900, 1600, null)
        assertEquals(0, portraitCenter.left)
        assertEquals(350, portraitCenter.top)
        assertEquals(900, portraitCenter.size)

        // Pick right person in a 1600x900 two-person photo: box (960..1360, 90..490) -> 400x400 square
        val rightPerson = computeSquareCropPixels(1600, 900, AvatarNormalizedBox(0.60, 0.10, 0.85, 0.544444))
        assertEquals(400, rightPerson.size)
        assertEquals(960, rightPerson.left)
        assertEquals(90, rightPerson.top)

        // Box hugging bottom-right corner gets clamped cleanly inside image bounds
        val corner = computeSquareCropPixels(1000, 800, AvatarNormalizedBox(0.85, 0.60, 1.0, 1.0))
        assertEquals(320, corner.size)
        assertEquals(1000 - 320, corner.left)
        assertEquals(800 - 320, corner.top)

        // Invalid boxes throw avatar_crop_invalid
        try {
            AvatarNormalizedBox(0.5, 0.5, 0.51, 0.6)
            fail("Expected invalid narrow box to throw")
        } catch (expected: IllegalArgumentException) {
            assertEquals("avatar_crop_invalid", expected.message)
        }
    }

    @Test
    fun `approval policy requires confirmation only for apply`() {
        val tool = createOrbisAvatarTool(FakeAvatarBackend(), modelSupportsImages = true)
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "status") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "inspect_photo"); put("photo_id", "p1") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "crop_preview"); put("photo_id", "p1") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "apply"); put("target", "ai"); put("photo_id", "p1") }))
        assertEquals("orbis:avatar:apply", tool.hostApproval?.stableId)
    }

    @Test
    fun `full vision workflow inspects crops previews and applies ai and human avatars`() = runBlocking {
        val backend = FakeAvatarBackend(allowSelf = true, allowHuman = true)
        val tool = createOrbisAvatarTool(backend, modelSupportsImages = true)

        val statusParts = tool.execute(buildJsonObject { put("action", "status") })
        val statusJson = parseJson(statusParts)
        assertTrue(statusJson.getValue("ok").jsonPrimitive.boolean)
        assertEquals(2, statusParts.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals("global_default", statusJson.getValue("human_avatar_scope").jsonPrimitive.content)

        val inspectParts = tool.execute(buildJsonObject {
            put("action", "inspect_photo")
            put("photo_id", "p1")
        })
        val inspectJson = parseJson(inspectParts)
        assertEquals(1600, inspectJson.getValue("width").jsonPrimitive.int)
        assertEquals(2, inspectJson.getValue("detected_faces").jsonArray.size)
        assertEquals(1, inspectParts.filterIsInstance<UIMessagePart.Image>().size)

        val cropParts = tool.execute(buildJsonObject {
            put("action", "crop_preview")
            put("image_id", "img1")
            put("left", 0.60)
            put("top", 0.10)
            put("right", 0.85)
            put("bottom", 0.54)
        })
        val cropJson = parseJson(cropParts)
        val previewId = cropJson.getValue("preview_id").jsonPrimitive.content
        assertTrue(previewId.startsWith("avp_"))
        assertEquals(1, cropParts.filterIsInstance<UIMessagePart.Image>().size)

        val applyAiParts = tool.execute(buildJsonObject {
            put("action", "apply")
            put("target", "ai")
            put("preview_id", previewId)
        })
        val applyAiJson = parseJson(applyAiParts)
        assertTrue(applyAiJson.getValue("applied").jsonPrimitive.boolean)
        assertEquals("assistant_self", applyAiJson.getValue("scope").jsonPrimitive.content)
        assertTrue(backend.useAssistantAvatar)
        assertNotNull(backend.prevAiAvatar)
        assertEquals(1, applyAiParts.filterIsInstance<UIMessagePart.Image>().size)

        val applyHumanParts = tool.execute(buildJsonObject {
            put("action", "apply")
            put("target", "human")
            put("photo_id", "p1")
            put("left", 0.15)
            put("top", 0.12)
            put("right", 0.38)
            put("bottom", 0.56)
        })
        val applyHumanJson = parseJson(applyHumanParts)
        assertTrue(applyHumanJson.getValue("applied").jsonPrimitive.boolean)
        assertEquals("assistant_human_override", applyHumanJson.getValue("scope").jsonPrimitive.content)
        assertNotNull(backend.customUserAvatar)
        assertEquals(2, backend.appliedCalls.size)
    }

    @Test
    fun `permission switches block unauthorized apply and non vision model degrades cleanly`() = runBlocking {
        val backend = FakeAvatarBackend(allowSelf = false, allowHuman = false)
        val tool = createOrbisAvatarTool(backend, modelSupportsImages = false)

        val statusParts = tool.execute(buildJsonObject { put("action", "status") })
        val statusJson = parseJson(statusParts)
        assertTrue(statusJson.getValue("ok").jsonPrimitive.boolean)
        assertFalse(statusJson.getValue("vision_supported").jsonPrimitive.boolean)
        assertEquals(0, statusParts.filterIsInstance<UIMessagePart.Image>().size)

        val deniedSelf = parseJson(tool.execute(buildJsonObject {
            put("action", "apply")
            put("target", "ai")
            put("photo_id", "p1")
        }))
        assertFalse(deniedSelf.getValue("ok").jsonPrimitive.boolean)
        assertEquals("avatar_permission_denied_self", deniedSelf.getValue("code").jsonPrimitive.content)

        val deniedHuman = parseJson(tool.execute(buildJsonObject {
            put("action", "apply")
            put("target", "human")
            put("photo_id", "p1")
        }))
        assertFalse(deniedHuman.getValue("ok").jsonPrimitive.boolean)
        assertEquals("avatar_permission_denied_human", deniedHuman.getValue("code").jsonPrimitive.content)

        val expired = parseJson(tool.execute(buildJsonObject {
            put("action", "apply")
            put("target", "ai")
            put("preview_id", "avp_000000000000dead")
        }))
        assertFalse(expired.getValue("ok").jsonPrimitive.boolean)
        assertEquals("avatar_preview_expired", expired.getValue("code").jsonPrimitive.content)
    }

    @Test
    fun `assistant effectiveUserAvatar and FileProtection cover overrides and rollback snapshots`() {
        val root = Files.createTempDirectory("orbis-avatar-protect").toFile()
        try {
            val uploadDir = File(root, "upload").apply { mkdirs() }
            val aiNow = File(uploadDir, "ai-now.jpg").apply { writeBytes(byteArrayOf(1)) }
            val aiPrev = File(uploadDir, "ai-prev.jpg").apply { writeBytes(byteArrayOf(2)) }
            val userOverride = File(uploadDir, "user-override.jpg").apply { writeBytes(byteArrayOf(3)) }
            val userPrev = File(uploadDir, "user-prev.jpg").apply { writeBytes(byteArrayOf(4)) }

            val assistant = Assistant(
                name = "阿止",
                avatar = Avatar.Image(aiNow.toURI().toString()),
                previousAssistantAvatar = Avatar.Image(aiPrev.toURI().toString()),
                customUserAvatar = Avatar.Image(userOverride.toURI().toString()),
                previousCustomUserAvatar = Avatar.Image(userPrev.toURI().toString()),
            )
            assertEquals(Avatar.Image(userOverride.toURI().toString()), assistant.effectiveUserAvatar(Avatar.Emoji("🌸")))
            assertEquals(Avatar.Emoji("🌸"), assistant.copy(customUserAvatar = null).effectiveUserAvatar(Avatar.Emoji("🌸")))

            val protected = protectedAppearancePaths(root, Settings(init = false, assistants = listOf(assistant)))
            assertTrue("upload/ai-now.jpg" in protected)
            assertTrue("upload/ai-prev.jpg" in protected)
            assertTrue("upload/user-override.jpg" in protected)
            assertTrue("upload/user-prev.jpg" in protected)
        } finally {
            root.deleteRecursively()
        }
    }
}
