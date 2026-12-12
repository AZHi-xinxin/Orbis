package me.rerere.rikkahub.data.orbis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

class OrbisStickerImageImportTest {

    private class MemoryStickerStorage : OrbisStickerStorage {
        private var manifest: String? = null
        val images = linkedMapOf<String, ByteArray>()
        override fun readManifest(): String? = manifest
        override fun writeManifest(text: String) { manifest = text }
        override fun writeImageExclusive(id: String, bytes: ByteArray) {
            check(id !in images)
            images[id] = bytes.copyOf()
        }
        override fun readImage(id: String): ByteArray = images.getValue(id).copyOf()
        override fun largestImageNumber(): Int =
            images.keys.maxOfOrNull { it.removePrefix("st").toInt() } ?: 0
        override fun totalImageBytes(): Long = images.values.sumOf { it.size.toLong() }
    }

    private fun u16be(v: Int): ByteArray = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
    private fun u32be(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )
    private fun u32le(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )

    private fun minimalJpeg(
        width: Int = 320,
        height: Int = 240,
        app1Payload: ByteArray? = null,
        progressiveSecondScan: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // Optional APP1 (e.g. EXIF containing an embedded thumbnail with its own FF D9)
        if (app1Payload != null) {
            out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte()))
            out.write(u16be(2 + app1Payload.size))
            out.write(app1Payload)
        }
        // SOF0 / SOF2
        val sofMarker = if (progressiveSecondScan) 0xC2 else 0xC0
        out.write(byteArrayOf(0xFF.toByte(), sofMarker.toByte()))
        out.write(u16be(11)) // length: 2 + 1 + 2 + 2 + 1 + 3
        out.write(8) // precision
        out.write(u16be(height))
        out.write(u16be(width))
        out.write(1) // components
        out.write(byteArrayOf(1, 0x11, 0))
        // First SOS
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        out.write(u16be(8))
        out.write(byteArrayOf(1, 1, 0, 0, 63, 0))
        // Entropy data containing byte-stuffed 0xFF00 and RST0 (0xFFD0)
        out.write(byteArrayOf(0x12, 0xFF.toByte(), 0x00, 0x34, 0xFF.toByte(), 0xD0.toByte(), 0x56))
        if (progressiveSecondScan) {
            // Subsequent DHT + SOS scan before final EOI
            out.write(byteArrayOf(0xFF.toByte(), 0xC4.toByte()))
            out.write(u16be(4))
            out.write(byteArrayOf(0x00, 0x00))
            out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
            out.write(u16be(8))
            out.write(byteArrayOf(1, 1, 0, 1, 63, 0))
            out.write(byteArrayOf(0x78, 0xFF.toByte(), 0x00, 0x9A.toByte()))
        }
        // EOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun pngChunk(type: String, payload: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(payload)
        }.value.toInt()
        val out = ByteArrayOutputStream()
        out.write(u32be(payload.size))
        out.write(typeBytes)
        out.write(payload)
        out.write(u32be(crc))
        return out.toByteArray()
    }

    private fun minimalPng(width: Int = 64, height: Int = 48): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        val ihdr = ByteArrayOutputStream().apply {
            write(u32be(width))
            write(u32be(height))
            write(byteArrayOf(8, 2, 0, 0, 0))
        }.toByteArray()
        out.write(pngChunk("IHDR", ihdr))
        out.write(pngChunk("IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01)))
        out.write(pngChunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    private fun minimalWebpVp8l(width: Int = 128, height: Int = 96): ByteArray {
        val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
        val vp8lPayload = ByteArrayOutputStream().apply {
            write(0x2F)
            write(u32le(bits))
            write(0x00) // even chunk length = 6
        }.toByteArray()
        val riffPayloadSize = 4 + 8 + vp8lPayload.size
        return ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            write(u32le(riffPayloadSize))
            write("WEBP".toByteArray(Charsets.US_ASCII))
            write("VP8L".toByteArray(Charsets.US_ASCII))
            write(u32le(vp8lPayload.size))
            write(vp8lPayload)
        }.toByteArray()
    }

    private fun minimalGif(width: Int = 32, height: Int = 32): ByteArray {
        return ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf((width and 0xFF).toByte(), ((width ushr 8) and 0xFF).toByte()))
            write(byteArrayOf((height and 0xFF).toByte(), ((height ushr 8) and 0xFF).toByte()))
            write(byteArrayOf(0x00, 0x00, 0x00)) // LSD packed=0 (no GCT)
            // Graphic Control Extension (0x21 0xF9) with 4-byte sub-block + 0x00 terminator
            write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x00, 0x00, 0x00, 0x00, 0x00))
            // Image Descriptor (0x2C) with LZW min code size + 2-byte data sub-block + terminator
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0))
            write(byteArrayOf(0x02, 0x02, 0x4C, 0x01, 0x00))
            // Trailer
            write(0x3B)
        }.toByteArray()
    }

    @Test fun vivoSmartshotJpegTrailerIsLosslesslyTrimmedOnImportWhileInspectRemainsStrict() {
        val clean = minimalJpeg(320, 240)
        val vivoTrailer = (
            "vivo{\"com.vivo.smartshot.screenshot.scene\":\"com.tencent.mm.ui.LauncherUI\"," +
                "\"com.vivo.smartshot.screenshot.category\":\"com.tencent.mm\"," +
                "\"com.vivo.smartshot.screenshot.type\":\"fastshot\"," +
                "\"com.vivo.smartshot.screenshot.mode\":\"fullscreen\",\"version\":1000}\u0000\u0000\u0000?cameralbum!"
            ).toByteArray(Charsets.UTF_8)
        val withTrailer = clean + vivoTrailer

        // Strict repository layer still rejects raw uncleaned bytes directly.
        val directErr = assertThrows(OrbisStickerException::class.java) {
            OrbisStickerImages.inspect(withTrailer)
        }
        assertEquals("sticker_image_invalid", directErr.code)
        val storage = MemoryStickerStorage()
        val repo = OrbisStickerRepository(storage, now = { 1000L })
        val repoDirectErr = assertThrows(OrbisStickerException::class.java) {
            repo.importImage(withTrailer, listOf("测试", "表情"))
        }
        assertEquals("sticker_image_invalid", repoDirectErr.code)

        // Android import boundary strips the exact vendor trailer before handing clean bytes to core.importImage.
        val trimmed = OrbisStickerImages.stripTrailingContainerData(withTrailer)
        assertArrayEquals(clean, trimmed)
        assertEquals(OrbisStickerImages.Info("jpeg", 320, 240), OrbisStickerImages.inspect(trimmed))

        val saved = repo.importImage(trimmed, listOf("测试", "表情"))
        assertEquals("jpeg", saved.format)
        assertEquals(clean.size, saved.byteSize)
        assertArrayEquals(clean, storage.readImage(saved.id))
        // Reloading the repository must succeed against strict storage verification.
        val reloaded = OrbisStickerRepository(storage, now = { 2000L })
        assertEquals(1, reloaded.readSnapshot().stickers.size)
    }

    @Test fun exifEmbeddedThumbnailEoiDoesNotTruncateMainJpeg() {
        val embeddedThumb = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val clean = minimalJpeg(400, 300, app1Payload = embeddedThumb)
        val withTrailer = clean + "MPF-GAINMAP".toByteArray(Charsets.US_ASCII) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

        val trimmed = OrbisStickerImages.stripTrailingContainerData(withTrailer)
        assertArrayEquals(clean, trimmed)
        assertEquals(OrbisStickerImages.Info("jpeg", 400, 300), OrbisStickerImages.inspect(trimmed))
    }

    @Test fun progressiveJpegWithMultipleScansPreservesAllScansAndTrimsTrailingMetadata() {
        val clean = minimalJpeg(512, 384, progressiveSecondScan = true)
        val withTrailer = clean + "vivo-trailer-payload".toByteArray(Charsets.UTF_8)

        val trimmed = OrbisStickerImages.stripTrailingContainerData(withTrailer)
        assertArrayEquals(clean, trimmed)
        assertEquals(OrbisStickerImages.Info("jpeg", 512, 384), OrbisStickerImages.inspect(trimmed))
    }

    @Test fun pngWebpAndGifTrailingMetadataAreLosslesslyTrimmed() {
        val cleanPng = minimalPng(64, 48)
        assertArrayEquals(cleanPng, OrbisStickerImages.stripTrailingContainerData(cleanPng + byteArrayOf(0, 1, 2, 3)))
        assertEquals(OrbisStickerImages.Info("png", 64, 48), OrbisStickerImages.inspect(cleanPng))

        val cleanWebp = minimalWebpVp8l(128, 96)
        assertArrayEquals(cleanWebp, OrbisStickerImages.stripTrailingContainerData(cleanWebp + "EXTRA".toByteArray()))
        assertEquals(OrbisStickerImages.Info("webp", 128, 96), OrbisStickerImages.inspect(cleanWebp))

        val cleanGif = minimalGif(32, 32)
        assertArrayEquals(cleanGif, OrbisStickerImages.stripTrailingContainerData(cleanGif + byteArrayOf(0, 0, 0) + "TRAIL".toByteArray()))
        assertEquals(OrbisStickerImages.Info("gif", 32, 32), OrbisStickerImages.inspect(cleanGif))
    }

    @Test fun truncatedJpegAndBadCrcPngAreStillRejected() {
        val truncatedJpeg = minimalJpeg(100, 100).dropLast(2).toByteArray()
        val errJpeg = assertThrows(OrbisStickerException::class.java) {
            OrbisStickerImages.inspect(OrbisStickerImages.stripTrailingContainerData(truncatedJpeg))
        }
        assertEquals("sticker_image_invalid", errJpeg.code)

        val badPng = minimalPng(64, 48).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        val errPng = assertThrows(OrbisStickerException::class.java) {
            OrbisStickerImages.inspect(OrbisStickerImages.stripTrailingContainerData(badPng + byteArrayOf(0x00)))
        }
        assertEquals("sticker_image_invalid", errPng.code)
    }
}
