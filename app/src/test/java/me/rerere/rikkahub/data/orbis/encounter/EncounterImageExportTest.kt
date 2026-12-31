package me.rerere.rikkahub.data.orbis.encounter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

class EncounterImageExportTest {

    private fun buildMinimalPng(width: Int = 640, height: Int = 480): ByteArray {
        val buf = ByteBuffer.allocate(33)
        buf.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        buf.putInt(13) // IHDR length
        buf.put("IHDR".toByteArray(Charsets.US_ASCII))
        buf.putInt(width)
        buf.putInt(height)
        buf.put(8) // bit depth
        buf.put(6) // RGBA
        buf.put(0); buf.put(0); buf.put(0)
        buf.putInt(0) // dummy CRC for header-structure test
        return buf.array()
    }

    @Test
    fun classifyDownloadUrlOnlyAllowsDataPngAndSameOriginBlob() {
        assertEquals(
            EncounterDownloadKind.DATA_PNG,
            EncounterImageExport.classifyDownloadUrl("data:image/png;base64,iVBORw0KGgo="),
        )
        assertEquals(
            EncounterDownloadKind.DATA_PNG,
            EncounterImageExport.classifyDownloadUrl("DATA:image/png;charset=utf-8;base64,iVBORw0KGgo="),
        )
        assertEquals(
            EncounterDownloadKind.SAME_ORIGIN_BLOB,
            EncounterImageExport.classifyDownloadUrl(
                "blob:https://consult.azhi-xinxin.cn/550e8400-e29b-41d4-a716-446655440000",
                "image/png",
            ),
        )
        assertEquals(
            EncounterDownloadKind.SAME_ORIGIN_BLOB,
            EncounterImageExport.classifyDownloadUrl(
                "blob:https://consult.azhi-xinxin.cn/550e8400-e29b-41d4-a716-446655440000",
                "",
            ),
        )

        // Reject foreign blobs, external URLs, file URLs, non-PNG data URLs, and non-PNG MIME types
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("blob:https://evil.example/uuid", "image/png"),
        )
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("https://consult.azhi-xinxin.cn/encounter/souvenir.png", "image/png"),
        )
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("file:///sdcard/Download/x.png", "image/png"),
        )
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("data:image/jpeg;base64,/9j/4AAQ", "image/jpeg"),
        )
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("data:text/html;base64,PGgxPmg8L2gxPg==", "text/html"),
        )
        assertEquals(
            EncounterDownloadKind.UNSUPPORTED,
            EncounterImageExport.classifyDownloadUrl("blob:https://consult.azhi-xinxin.cn/uuid", "text/html"),
        )
    }

    @Test
    fun decodeAndValidatePngDataUrlChecksSignatureAndIhdrBounds() {
        val rawPng = buildMinimalPng(1200, 900)
        val dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(rawPng)

        val decoded = EncounterImageExport.decodeAndValidatePngDataUrl(dataUrl)
        assertNotNull(decoded)
        assertEquals(1200, decoded!!.width)
        assertEquals(900, decoded.height)
        assertArrayEquals(rawPng, decoded.bytes)

        // Reject JPEG bytes disguised as data:image/png
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(30)
        val fakeDataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(fakeJpeg)
        assertNull(EncounterImageExport.decodeAndValidatePngDataUrl(fakeDataUrl))

        // Reject zero or oversized dimensions
        val zeroPng = "data:image/png;base64," + Base64.getEncoder().encodeToString(buildMinimalPng(0, 480))
        val hugePng = "data:image/png;base64," + Base64.getEncoder().encodeToString(buildMinimalPng(9000, 480))
        assertNull(EncounterImageExport.decodeAndValidatePngDataUrl(zeroPng))
        assertNull(EncounterImageExport.decodeAndValidatePngDataUrl(hugePng))

        // Reject truncated / corrupt base64
        assertNull(EncounterImageExport.decodeAndValidatePngDataUrl("data:image/png;base64,!!!notbase64!!!"))
        assertNull(EncounterImageExport.decodeAndValidatePngDataUrl("data:image/png;base64,iVBORw0K"))
    }

    @Test
    fun contentDispositionAndFileNameSanitizerPreserveChineseAndBlockTraversal() {
        assertEquals(
            "栖居纪念_灯火草甸.png",
            EncounterImageExport.extractFileNameFromContentDisposition(
                "attachment; filename*=UTF-8''%E6%A0%96%E5%B1%85%E7%BA%AA%E5%BF%B5_%E7%81%AF%E7%81%AB%E8%8D%89%E7%94%B8.png",
            ),
        )
        assertEquals(
            "souvenir.png",
            EncounterImageExport.extractFileNameFromContentDisposition("attachment; filename=\"souvenir.png\""),
        )
        assertEquals(
            "栖居纪念_灯火草甸.png",
            EncounterImageExport.sanitizePngFileName("栖居纪念_灯火草甸.png", "20261228_145000"),
        )
        assertEquals(
            "evil.png",
            EncounterImageExport.sanitizePngFileName("../../etc/evil.html", "20261228_145000"),
        )
        assertEquals(
            "相遇纪念_20261228_145000.png",
            EncounterImageExport.sanitizePngFileName("...///", "20261228_145000"),
        )
    }

    @Test
    fun bridgeMessagesAndOneTimeBlobTokensEnforceSingleUseAndTtl() {
        val rawPng = buildMinimalPng(320, 240)
        val dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(rawPng)

        val direct = EncounterImageExport.parseBridgeMessage(
            """{"type":"save_png","reqId":"img_123_1","fileName":"栖居纪念.png","dataUrl":"$dataUrl"}""",
        )
        assertTrue(direct is EncounterImageSaveRequest.DirectSave)
        assertEquals("img_123_1", (direct as EncounterImageSaveRequest.DirectSave).reqId)
        assertEquals("栖居纪念.png", direct.fileName)

        // Reject unsafe reqId characters
        assertNull(
            EncounterImageExport.parseBridgeMessage(
                """{"type":"save_png","reqId":"bad;alert(1)","dataUrl":"$dataUrl"}""",
            ),
        )

        val store = EncounterBlobDownloadTokenStore(ttlMs = 15_000L)
        val token = store.issue("栖居纪念.png", nowMs = 1_000L)
        val (ok1, name1) = store.consume(token, nowMs = 5_000L)
        assertTrue(ok1)
        assertEquals("栖居纪念.png", name1)
        // Replay rejected (single-use)
        val (ok2, _) = store.consume(token, nowMs = 5_001L)
        assertFalse(ok2)

        // Expired token rejected
        val expiredToken = store.issue("old.png", nowMs = 1_000L)
        val (okExpired, _) = store.consume(expiredToken, nowMs = 20_000L)
        assertFalse(okExpired)
    }
}
