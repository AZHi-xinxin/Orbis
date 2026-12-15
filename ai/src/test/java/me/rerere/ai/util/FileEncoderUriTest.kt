package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileEncoderUriTest {

    @Test
    fun canonicalFileUriEmitsThreeSlashesAndResolverAcceptsBothSingleAndTripleSlash() {
        val dir = Files.createTempDirectory("orbis uri test ").toFile()
        try {
            val file = File(dir, "frame 01.jpg")
            file.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))

            val canonical = file.toCanonicalFileUriString()
            assertTrue("Canonical URI must start with file:///, got $canonical", canonical.startsWith("file:///"))
            assertEquals(file.absoluteFile.path, resolveLocalFileFromUri(canonical)?.path)

            // JVM File.toURI() produces single-slash file:/...
            val jvmUri = file.toURI().toString()
            assertTrue("JVM toURI starts with file:/, got $jvmUri", jvmUri.startsWith("file:/"))
            assertEquals(file.absoluteFile.path, resolveLocalFileFromUri(jvmUri)?.path)

            // Reject non-empty authority & non-file schemes
            assertNull(resolveLocalFileFromUri("file://remote-host/etc/passwd"))
            assertNull(resolveLocalFileFromUri("https://example.com/a.jpg"))
            assertNull(resolveLocalFileFromUri("content://media/external/images/1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun imageVideoAndAudioEncodeBase64NeverRejectJvmSingleSlashFileUriAsUnsupportedFormat() {
        val missing = File("/tmp/orbis-missing-file-uri-probe-${System.nanoTime()}.jpg")
        val jvmSingleSlash = missing.toURI().toString()
        val canonical = missing.toCanonicalFileUriString()

        for (uri in listOf(jvmSingleSlash, canonical)) {
            val imgErr = UIMessagePart.Image(uri).encodeBase64(true).exceptionOrNull()
            assertNotNull(imgErr)
            assertFalse("Image must not fail with Unsupported URL format for $uri: $imgErr", imgErr!!.message.orEmpty().contains("Unsupported URL format"))
            assertTrue("Missing file should fail with File does not exist: $imgErr", imgErr.message.orEmpty().contains("File does not exist"))

            val vidErr = UIMessagePart.Video(uri).encodeBase64(true).exceptionOrNull()
            assertNotNull(vidErr)
            assertTrue(vidErr!!.message.orEmpty().contains("File does not exist"))

            val audErr = UIMessagePart.Audio(uri).encodeBase64(true).exceptionOrNull()
            assertNotNull(audErr)
            assertTrue(audErr!!.message.orEmpty().contains("File does not exist"))
        }

        // Also verify real wire video encoding accepts both file:/ and file:///
        val tmpMp4 = Files.createTempFile("orbis-vid-uri", ".mp4").toFile()
        try {
            val ftyp = byteArrayOf(0, 0, 0, 12, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
            tmpMp4.writeBytes(ftyp)
            val fromSingle = UIMessagePart.Video(tmpMp4.toURI().toString()).encodeWireVideo().getOrThrow()
            val fromCanonical = UIMessagePart.Video(tmpMp4.toCanonicalFileUriString()).encodeWireVideo().getOrThrow()
            assertEquals("video/mp4", fromSingle.mimeType)
            assertEquals(fromSingle, fromCanonical)
        } finally {
            tmpMp4.delete()
        }
    }
}
