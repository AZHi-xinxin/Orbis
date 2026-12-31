package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class CropLauncherFormatTest {

    @Test
    fun jpegMagicBytesExportAsJpegEvenWithMisleadingHints() {
        val jpegHeader = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(),
            0x00, 0x10, 'E'.code.toByte(), 'x'.code.toByte(),
        )
        val kind = resolveCropOutputKind(
            headerBytes = jpegHeader,
            mimeType = "image/png",
            fileNameOrPath = "photo.png",
        )
        assertEquals(CropOutputKind.JPEG, kind)
        assertEquals("jpg", kind.extension)
        assertEquals(90, kind.quality)
    }

    @Test
    fun pngMagicBytesPreservePngEvenWhenCopiedIntoTempJpgFile() {
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47,
            0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val kind = resolveCropOutputKind(
            headerBytes = pngHeader,
            mimeType = null,
            fileNameOrPath = "pick_temp_1700000000000.jpg",
        )
        assertEquals(CropOutputKind.PNG, kind)
        assertEquals("png", kind.extension)
        assertEquals(100, kind.quality)
    }

    @Test
    fun webpMagicBytesPreservePngForTransparencySafety() {
        val webpHeader = "RIFF\u0024\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        val kind = resolveCropOutputKind(
            headerBytes = webpHeader,
            mimeType = null,
            fileNameOrPath = "pick_temp_1700000000000.jpg",
        )
        assertEquals(CropOutputKind.PNG, kind)
    }

    @Test
    fun fallsBackToMimeAndFilenameWhenHeaderUnavailable() {
        assertEquals(
            CropOutputKind.PNG,
            resolveCropOutputKind(headerBytes = null, mimeType = "IMAGE/PNG", fileNameOrPath = "avatar.jpg"),
        )
        assertEquals(
            CropOutputKind.JPEG,
            resolveCropOutputKind(headerBytes = null, mimeType = "image/heic", fileNameOrPath = "IMG_0001.heic"),
        )
        assertEquals(
            CropOutputKind.PNG,
            resolveCropOutputKind(headerBytes = byteArrayOf(0x01, 0x02), mimeType = null, fileNameOrPath = "sticker.PNG"),
        )
        assertEquals(
            CropOutputKind.JPEG,
            resolveCropOutputKind(headerBytes = null, mimeType = null, fileNameOrPath = "camera_1234.jpg"),
        )
        assertEquals(
            CropOutputKind.JPEG,
            resolveCropOutputKind(headerBytes = null, mimeType = null, fileNameOrPath = null),
        )
    }
}
