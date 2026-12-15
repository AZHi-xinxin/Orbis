package me.rerere.rikkahub.data.orbis.market

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class MarketStickerCompressorTest {
    private fun pngChunk(kind: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array()
        val k = kind.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(k); update(payload) }.value.toInt()
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
        out.write(len); out.write(k); out.write(payload); out.write(crcBytes)
        return out.toByteArray()
    }

    private fun samplePng(animated: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(64).putInt(64).put(8).put(2).put(0).put(0).put(0).array()
        out.write(pngChunk("IHDR", ihdr))
        if (animated) out.write(pngChunk("acTL", ByteArray(8)))
        out.write(pngChunk("IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01)))
        out.write(pngChunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    private fun sampleWebp(animatedFlag: Boolean, animChunk: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        val vp8x = ByteArray(10)
        if (animatedFlag) vp8x[0] = 0x02
        body.write("VP8X".toByteArray(Charsets.US_ASCII))
        body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(10).array())
        body.write(vp8x)
        if (animChunk) {
            body.write("ANIM".toByteArray(Charsets.US_ASCII))
            body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(6).array())
            body.write(ByteArray(6))
        }
        val payload = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array())
        out.write(payload)
        return out.toByteArray()
    }

    @Test fun `rejects gif apng and animated webp`() {
        assertThrows(IllegalArgumentException::class.java) {
            assertStaticStickerBytes("GIF89a123456".toByteArray(Charsets.US_ASCII))
        }
        assertThrows(IllegalArgumentException::class.java) {
            assertStaticStickerBytes("GIF87a123456".toByteArray(Charsets.US_ASCII))
        }
        assertThrows(IllegalArgumentException::class.java) {
            assertStaticStickerBytes(samplePng(animated = true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            assertStaticStickerBytes(sampleWebp(animatedFlag = true, animChunk = false))
        }
        assertThrows(IllegalArgumentException::class.java) {
            assertStaticStickerBytes(sampleWebp(animatedFlag = false, animChunk = true))
        }
    }

    @Test fun `accepts static png and static webp`() {
        assertStaticStickerBytes(samplePng(animated = false))
        assertStaticStickerBytes(sampleWebp(animatedFlag = false, animChunk = false))
    }

    @Test fun `market guard accepts gif and static formats while still rejecting apng and animated webp`() {
        assertSupportedMarketStickerBytes("GIF89a123456".toByteArray(Charsets.US_ASCII))
        assertSupportedMarketStickerBytes(samplePng(animated = false))
        assertSupportedMarketStickerBytes(sampleWebp(animatedFlag = false, animChunk = false))
        assertThrows(IllegalArgumentException::class.java) {
            assertSupportedMarketStickerBytes(samplePng(animated = true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            assertSupportedMarketStickerBytes(sampleWebp(animatedFlag = true, animChunk = false))
        }
    }

    @Test fun `scaled size preserves aspect ratio within 320px`() {
        assertEquals(120 to 80, marketStickerScaledSize(120, 80, 320))
        assertEquals(320 to 160, marketStickerScaledSize(1000, 500, 320))
        assertEquals(160 to 320, marketStickerScaledSize(500, 1000, 320))
        assertEquals(320 to 320, marketStickerScaledSize(640, 640, 320))
    }
}
