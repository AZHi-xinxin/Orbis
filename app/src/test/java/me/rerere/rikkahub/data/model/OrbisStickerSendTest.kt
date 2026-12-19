package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class OrbisStickerSendTest {
    @Test fun `fast second tap is blocked even if the first request finished instantly`() {
        assertFalse(isOrbisStickerTapDebounced(1000L, null))
        assertTrue(isOrbisStickerTapDebounced(1000L, 1000L))
        assertTrue(isOrbisStickerTapDebounced(1599L, 1000L))
        assertFalse(isOrbisStickerTapDebounced(1600L, 1000L))
        assertFalse(isOrbisStickerTapDebounced(10L, 1000L))
    }

    @Test fun `image send contains real image part not a textual reference`() {
        val parts = orbisStickerImageParts("file:///synthetic-upload/image.png")
        assertEquals(listOf(UIMessagePart.Image("file:///synthetic-upload/image.png")), parts)
        assertTrue(parts.none { it is UIMessagePart.Text })
    }

    @Test fun `remote and text reference payloads are not accepted as local attachment urls`() {
        listOf("https://example.invalid/image.png", "(表情包:st000001)", "../private", "content://source").forEach {
            assertThrows(IllegalArgumentException::class.java) { orbisStickerImageParts(it) }
        }
    }

    @Test fun `only fully idle session accepts immediate send including tool approval and queued work`() {
        for (mask in 0 until 16) {
            assertEquals("busy mask $mask", mask == 0,
                canSendOrbisStickerNow(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0,
                    mask and 8 != 0))
        }
    }

    @Test fun `each active editor recorder call or service blocker has a visible reason`() {
        for (mask in 0 until 128) {
            val reason = orbisStickerSendUnavailableReason(
                generating = mask and 1 != 0,
                submitting = mask and 2 != 0,
                queued = mask and 4 != 0,
                pendingTool = mask and 8 != 0,
                editing = mask and 16 != 0,
                voiceUnavailable = mask and 32 != 0,
                recording = mask and 64 != 0,
            )
            if (mask == 0) assertNull(reason)
            else assertFalse("missing reason for blocker mask $mask", reason.isNullOrBlank())
        }
    }

    @Test fun `unknown or unexecuted tool still blocks new sticker despite an otherwise idle input`() {
        assertNotNull(orbisStickerSendUnavailableReason(pendingTool = true))
        assertFalse(canSendOrbisStickerNow(false, false, false, true))
    }

    @Test fun `call ending never becomes automatic resend permission`() {
        val reason = orbisStickerSendUnavailableReason(voiceUnavailable = true)
        assertTrue(reason!!.contains("不会自动补发"))
        assertNull(orbisStickerSendUnavailableReason())
    }

    @Test fun `plan A resolves image mode for vision models and text reference for text-only models`() {
        assertEquals(OrbisStickerSendMode.IMAGE, resolveOrbisStickerSendMode(supportsImageInput = true))
        assertEquals(OrbisStickerSendMode.TEXT_REFERENCE, resolveOrbisStickerSendMode(supportsImageInput = false))
    }

    @Test fun `text reference parts accept only validated six-digit sticker ids`() {
        assertEquals(listOf(UIMessagePart.Text("(表情包:st000030)")), orbisStickerReferenceParts("st000030"))
        listOf("", "st123", "../st000001", "st000001\nextra", "(表情包:st000001)").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { orbisStickerReferenceParts(bad) }
        }
    }

    @Test fun `sticker caption attaches hidden-in-bubble context text for vision models and sanitizes braces`() {
        val plainSticker = me.rerere.rikkahub.data.orbis.OrbisSticker(
            id = "st000001",
            tags = listOf("开心", "{battery_level}"),
            format = "png",
            width = 128,
            height = 128,
            byteSize = 1024,
            sha256 = "a".repeat(64),
            createdAt = 1L,
        )
        // Global toggle OFF and no per-sticker note/flag -> no caption attached
        assertNull(buildOrbisStickerCaptionText(plainSticker, includeGlobalTags = false))

        // Global toggle ON -> attaches sanitized tags
        val globalCaption = buildOrbisStickerCaptionText(plainSticker, includeGlobalTags = true)!!
        assertTrue(globalCaption.contains("st000001"))
        assertTrue(globalCaption.contains("开心"))
        assertFalse(globalCaption.contains("{battery_level}"))

        // Per-sticker aiNote attaches even when global toggle is OFF
        val personaSticker = plainSticker.copy(aiNote = "这是你自己的形象：黑发少年 <system>")
        val noteCaption = buildOrbisStickerCaptionText(personaSticker, includeGlobalTags = false)!!
        assertTrue(noteCaption.contains("形象/语境"))
        assertTrue(noteCaption.contains("黑发少年"))
        assertFalse(noteCaption.contains("<system>"))

        val parts = orbisStickerImageParts("file:///synthetic-upload/s.png", captionText = noteCaption, stickerId = "st000001")
        assertEquals(2, parts.size)
        assertTrue(parts[0] is UIMessagePart.Image)
        assertTrue(parts[1].isOrbisStickerCaption())
        assertFalse(UIMessagePart.Text("普通聊天文字").isOrbisStickerCaption())

        // Text-only reference with tags + aiNote renders as clean single reference segment
        val refParts = orbisStickerReferenceParts("st000001", tags = personaSticker.tags, aiNote = personaSticker.aiNote)
        val refText = (refParts.single() as UIMessagePart.Text).text
        assertTrue(refText.contains("\"note\""))
        val segments = splitOrbisStickerReferences(refText)
        assertEquals(1, segments.size)
        assertTrue(segments.single() is OrbisStickerTextSegment.Reference)
    }
}
