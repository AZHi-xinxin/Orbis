package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileEncoderWireVideoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectVideoMimeFromMagicBytesAndExtensions() {
        val mp4 = byteArrayOf(0, 0, 0, 20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        val mov = byteArrayOf(0, 0, 0, 20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'q'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(), ' '.code.toByte())
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0)
        assertEquals("video/mp4", detectVideoMimeFromBytes(mp4, "clip.bin"))
        assertEquals("video/quicktime", detectVideoMimeFromBytes(mov, "clip.bin"))
        assertEquals("video/webm", detectVideoMimeFromBytes(webm, "clip.webm"))
        assertEquals("video/x-matroska", detectVideoMimeFromBytes(webm, "clip.mkv"))
        assertNull(detectVideoMimeFromBytes("hello world".toByteArray(), "notes.txt"))
    }

    @Test
    fun encodeWireVideoEnforcesSizeLimitAndRealMime() {
        val file = tempFolder.newFile("sample.mov")
        val movBytes = byteArrayOf(
            0, 0, 0, 20,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'q'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(), ' '.code.toByte(),
            1, 2, 3, 4,
        )
        file.writeBytes(movBytes)
        val part = UIMessagePart.Video(file.toURI().toString())

        val ok = part.encodeWireVideo(maxBytes = 1024L).getOrThrow()
        assertEquals("video/quicktime", ok.mimeType)
        assertEquals(movBytes.size, ok.byteSize)

        val tooBig = part.encodeWireVideo(maxBytes = 8L)
        assertTrue(tooBig.isFailure)
    }
}
