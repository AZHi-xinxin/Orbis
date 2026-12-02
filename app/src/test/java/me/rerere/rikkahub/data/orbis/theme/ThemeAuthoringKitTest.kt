package me.rerere.rikkahub.data.orbis.theme

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ThemeAuthoringKitTest {
    private fun fixture(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("指南.txt")); zip.write("公开指南，不是用户设置".toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("示例.json")); zip.write("{\"name\":\"合成色盘\"}".toByteArray()); zip.closeEntry()
        }
    }.toByteArray()

    @Test fun exportedArchiveIsByteExactAndKeepsReadableUnicodeDocuments() {
        val bundled = fixture()
        val output = ByteArrayOutputStream()
        exportThemeAuthoringKit(bundled.inputStream(), output)
        assertArrayEquals(bundled, output.toByteArray())
        val entries = linkedMapOf<String, String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals(mapOf("指南.txt" to "公开指南，不是用户设置", "示例.json" to "{\"name\":\"合成色盘\"}"), entries)
    }

    @Test fun incompleteInvalidOrOversizedAssetNeverWritesAResult() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("synthetic read failure")
        }
        val oversized = object : InputStream() {
            private var remaining = 8 * 1024 * 1024 + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(len, remaining); b.fill(0, off, off + count); remaining -= count; return count
            }
        }
        for (input in listOf(broken, "not a ZIP".byteInputStream(), oversized)) {
            val output = ByteArrayOutputStream()
            assertTrue(runCatching { exportThemeAuthoringKit(input, output) }.isFailure)
            assertEquals(0, output.size())
        }
    }

    @Test fun destinationFailureIsNotReportedAsSuccessfulExport() {
        val output = object : OutputStream() {
            override fun write(b: Int) { throw IOException("synthetic document provider failure") }
        }
        val failure = runCatching { exportThemeAuthoringKit(fixture().inputStream(), output) }.exceptionOrNull()
        assertTrue(failure is IOException)
    }
}
