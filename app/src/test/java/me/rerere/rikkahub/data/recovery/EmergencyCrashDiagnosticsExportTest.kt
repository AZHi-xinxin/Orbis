package me.rerere.rikkahub.data.recovery

import me.rerere.rikkahub.utils.MAX_CRASH_REPORT_LENGTH
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

class EmergencyCrashDiagnosticsExportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun combinedReportPreservesFullSavedStackAndSystemSummaryWithoutChangingOldLimit() {
        val first = "FIRST\n"
        val last = "\nFINAL_CAUSE"
        val stack = first + "x".repeat(MAX_CRASH_REPORT_LENGTH - first.length - last.length) + last
        assertEquals(MAX_CRASH_REPORT_LENGTH, stack.length)
        val text = formatEmergencyCrashDiagnostics(EmergencySavedCrashReport(EmergencySavedCrashState.CAPTURED,
            "saved_backup", stack), "system\n" + "s".repeat(10_000))
        assertTrue(text.contains(stack))
        assertTrue(text.endsWith("[系统退出摘要]\nsystem\n" + "s".repeat(10_000) + "\n"))
        assertTrue(text.contains("私人输入或路径"))
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromSaved(text) }
        val report = EmergencyCrashReportExport.fromDiagnostics(text)
        val output = ByteArrayOutputStream()
        val receipt = report.saveVerified({ output }, { output.toByteArray().inputStream() })
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(bytes.size.toLong(), receipt.sizeBytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, receipt.sha256)
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromDiagnostics("x".repeat(EmergencyCrashReportExport.MAX_DIAGNOSTIC_LENGTH + 1)) }
    }

    @Test fun downloadPublishesOnlyAfterExactReadbackAndFailureOnlyDiscardsNewItem() {
        val report = EmergencyCrashReportExport.fromDiagnostics("原异常 FIRST\nFINAL_CAUSE")
        val valid = FakeDownload()
        val result = saveEmergencyCrashReportDownload(report, valid)
        assertEquals("diagnostic.txt", result.displayName)
        assertEquals(listOf("open", "read", "publish"), valid.calls)
        assertEquals(report.text, valid.output.toString("UTF-8"))
        for (bad in listOf("", "原异常 FIRST\nFINAL_CAUS", report.text + "extra")) {
            val failed = FakeDownload(bad)
            assertThrows(IllegalStateException::class.java) { saveEmergencyCrashReportDownload(report, failed) }
            assertEquals(listOf("open", "read", "discard-own"), failed.calls)
            assertEquals("原异常 FIRST\nFINAL_CAUSE", report.text)
        }
    }

    @Test fun publishFailureIsNotSuccessAndFixedDiagnosticDestinationCannotBecomeAnArchivePath() {
        val target = FakeDownload(failPublish = true)
        assertThrows(IllegalStateException::class.java) {
            saveEmergencyCrashReportDownload(EmergencyCrashReportExport.fromDiagnostics("synthetic"), target)
        }
        assertEquals(listOf("open", "read", "publish", "discard-own"), target.calls)
        val diagnostic = EmergencyDownloadKind.CRASH_REPORT
        assertEquals("text/plain", diagnostic.mimeType)
        assertEquals("Orbis Diagnostics", diagnostic.folder)
        assertTrue(diagnostic.filename.matches("Orbis-crash-diagnostic-20261201-1234.txt"))
        assertFalse(diagnostic.filename.matches("../settings.xml"))
        assertFalse(diagnostic.filename.matches("Orbis-emergency-123.zip"))
        assertEquals("application/zip", EmergencyDownloadKind.ARCHIVE.mimeType)
        assertEquals("Orbis Backups", EmergencyDownloadKind.ARCHIVE.folder)
        assertTrue(EmergencyDownloadKind.ARCHIVE.filename.matches("Orbis-emergency-123.zip"))
    }

    @Test fun rawEvidenceIsHiddenFromPreviewButPreservedExactlyInExportedTxt() {
        val directory = temporary.newFolder("shared_prefs")
        val raw = byteArrayOf(0xc3.toByte(), 0x28, 0xff.toByte(), 0, 65, 66)
        val backup = File(directory, "crash_handler.xml.bak").apply { writeBytes(raw) }
        val primary = File(directory, "crash_handler.xml").apply {
            writeText("<map><string name=\"stacktrace\">SYNTHETIC_PRIMARY 末尾原因</string></map>")
        }
        val primaryBefore = primary.readBytes()
        val saved = readEmergencySavedCrashReport(directory)
        val text = formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_SUMMARY")
        val encoded = Base64.getEncoder().encodeToString(raw)
        val report = EmergencyCrashReportExport.fromDiagnostics(text,
            formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_SUMMARY", includeRawFiles = false))
        assertTrue(report.previewText.contains("saved_report_state=unavailable"))
        assertTrue(report.previewText.contains("SYNTHETIC_PRIMARY 末尾原因"))
        assertTrue(report.previewText.contains("SYNTHETIC_SYSTEM_SUMMARY"))
        assertFalse(report.previewText.contains(encoded))
        assertFalse(report.previewText.contains(EMERGENCY_RAW_CRASH_SECTION))
        assertFalse(report.previewText.contains("BEGIN saved_backup"))
        assertTrue(report.previewText.contains("请保存 TXT"))

        val output = ByteArrayOutputStream()
        val receipt = report.saveVerified({ output }, { output.toByteArray().inputStream() })
        val exported = output.toString("UTF-8")
        assertEquals(text, exported)
        val sourceSha = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        val begin = "BEGIN saved_backup; bytes=${raw.size}; sha256=$sourceSha\n"
        assertTrue(exported.contains(begin))
        assertArrayEquals(raw, Base64.getDecoder().decode(exported.substringAfter(begin).substringBefore('\n')))
        assertTrue(exported.contains("\nEND saved_backup\n"))
        assertEquals(output.size().toLong(), receipt.sizeBytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(output.toByteArray()).joinToString("") { "%02x".format(it) }, receipt.sha256)
        assertArrayEquals(raw, backup.readBytes())
        assertArrayEquals(primaryBefore, primary.readBytes())
    }

    @Test fun diagnosticLimitAcceptsSixHundredThousandCharactersAndRejectsOverflow() {
        assertEquals(600_000, EmergencyCrashReportExport.MAX_DIAGNOSTIC_LENGTH)
        val first = "SYNTHETIC_FIRST\n"
        val last = "\nSYNTHETIC_FINAL_CAUSE"
        val text = first + "字".repeat(600_000 - first.length - last.length) + last
        val report = EmergencyCrashReportExport.fromDiagnostics(text)
        assertEquals(text, report.text)
        val output = ByteArrayOutputStream()
        report.saveVerified({ output }, { output.toByteArray().inputStream() })
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromDiagnostics(text + "x") }
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromDiagnostics("synthetic", text + "x") }
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromSaved(text) }
    }

    @Test fun bothMaximumRawCandidatesAndSystemSummaryFitWithoutTruncation() {
        val directory = temporary.newFolder("two_raw_candidates")
        val primaryBytes = ByteArray(196_608) { 65 }
        val backupBytes = ByteArray(196_608) { 66 }
        val primary = File(directory, "crash_handler.xml").apply { writeBytes(primaryBytes) }
        val backup = File(directory, "crash_handler.xml.bak").apply { writeBytes(backupBytes) }
        val system = "s".repeat(20_000)
        val saved = readEmergencySavedCrashReport(directory)
        val text = formatEmergencyCrashDiagnostics(saved, system)
        assertTrue(text.length < EmergencyCrashReportExport.MAX_DIAGNOSTIC_LENGTH)
        val report = EmergencyCrashReportExport.fromDiagnostics(text,
            formatEmergencyCrashDiagnostics(saved, system, includeRawFiles = false))
        assertTrue(report.previewText.contains(system))
        for ((source, bytes) in listOf("saved_primary" to primaryBytes, "saved_backup" to backupBytes)) {
            val encoded = Base64.getEncoder().encodeToString(bytes)
            assertTrue(report.text.contains("\n$encoded\nEND $source\n"))
            assertFalse(report.previewText.contains(encoded))
        }
        val output = ByteArrayOutputStream()
        report.saveVerified({ output }, { output.toByteArray().inputStream() })
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertArrayEquals(primaryBytes, primary.readBytes())
        assertArrayEquals(backupBytes, backup.readBytes())
    }

    @Test fun rawSectionMarkerInsideSavedStackDoesNotTruncateStructuredPreview() {
        val directory = temporary.newFolder("stack_contains_marker")
        val stack = "SYNTHETIC_FIRST\n$EMERGENCY_RAW_CRASH_SECTION\nSYNTHETIC_FINAL_CAUSE"
        val primary = File(directory, "crash_handler.xml").apply {
            writeText("<map><string name=\"stacktrace\">$stack</string></map>")
        }
        val raw = "synthetic malformed backup".toByteArray(Charsets.UTF_8)
        val backup = File(directory, "crash_handler.xml.bak").apply { writeBytes(raw) }
        val primaryBefore = primary.readBytes()
        val saved = readEmergencySavedCrashReport(directory)
        val full = formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_AFTER_STACK")
        val preview = formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_AFTER_STACK", includeRawFiles = false)
        val report = EmergencyCrashReportExport.fromDiagnostics(full, preview)

        assertTrue(report.previewText.contains(stack))
        assertTrue(report.previewText.contains("SYNTHETIC_SYSTEM_AFTER_STACK"))
        assertFalse(report.previewText.contains(Base64.getEncoder().encodeToString(raw)))
        assertFalse(report.previewText.contains("BEGIN saved_backup"))
        assertTrue(report.text.contains(stack))
        assertTrue(report.text.contains(Base64.getEncoder().encodeToString(raw)))
        val output = ByteArrayOutputStream()
        report.saveVerified({ output }, { output.toByteArray().inputStream() })
        assertArrayEquals(full.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertArrayEquals(primaryBefore, primary.readBytes())
        assertArrayEquals(raw, backup.readBytes())
    }

    private class FakeDownload(val replacement: String? = null, val failPublish: Boolean = false) : EmergencyDownloadDestination {
        val output = ByteArrayOutputStream()
        val calls = mutableListOf<String>()
        override fun openNew(): OutputStream { calls += "open"; return output }
        override fun readBack(): InputStream { calls += "read"; return replacement?.byteInputStream() ?: output.toByteArray().inputStream() }
        override fun publish(receipt: EmergencyArchiveExport.Receipt): String {
            calls += "publish"
            check(!failPublish)
            assertEquals(output.size().toLong(), receipt.sizeBytes)
            return "diagnostic.txt"
        }
        override fun discardIncomplete() { calls += "discard-own" }
    }
}
