package me.rerere.rikkahub.data.recovery

import me.rerere.rikkahub.utils.MAX_CRASH_REPORT_LENGTH
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64

class EmergencySavedCrashReportTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun prefs() = File(temporary.root, "shared_prefs")
    private fun write(xml: String, backup: Boolean = false): File {
        prefs().mkdirs()
        return File(prefs(), "crash_handler.xml" + if (backup) ".bak" else "").apply { writeText(xml) }
    }
    private fun xml(report: String) = "<map><boolean name=\"crashed\" value=\"true\"/>" +
        "<string name=\"stacktrace\">$report</string></map>"

    @Test fun missingReportIsExplicitAndDoesNotCreateState() {
        val result = readEmergencySavedCrashReport(prefs())
        assertEquals(EmergencySavedCrashState.NOT_CAPTURED, result.state)
        assertNull(result.text)
        assertFalse(prefs().exists())
        val report = formatEmergencyCrashDiagnostics(result, "synthetic system metadata")
        assertTrue(report.contains("未捕获"))
        assertTrue(report.contains("不代表没有发生闪退"))
    }

    @Test fun readsFreshUnicodeAndEntitiesWithoutChangingFlagsOrUnrelatedPreferences() {
        val primary = write(xml(" FIRST&#13;&#10;错误 🛠 &lt;frame&gt; &amp; tail\t "))
        val other = File(prefs(), "settings.xml").apply { writeText("not XML, never parsed") }
        val before = primary.readBytes()
        val result = readEmergencySavedCrashReport(prefs())
        assertEquals(EmergencySavedCrashState.CAPTURED, result.state)
        assertEquals(" FIRST\r\n错误 🛠 <frame> & tail\t ", result.text)
        assertArrayEquals(before, primary.readBytes())
        assertEquals("not XML, never parsed", other.readText())
        primary.writeText(xml("SECOND"))
        assertEquals("SECOND", readEmergencySavedCrashReport(prefs()).text)
        assertEquals(xml("SECOND"), primary.readText())
    }

    @Test fun backupHasPriorityWithoutRestoreOrFallbackOnInvalidBackup() {
        val primary = write(xml("PRIMARY"))
        val backup = write(xml("BACKUP"), backup = true)
        val before = primary.readBytes() to backup.readBytes()
        val result = readEmergencySavedCrashReport(prefs())
        assertEquals("BACKUP", result.text)
        assertEquals("saved_backup", result.source)
        assertArrayEquals(before.first, primary.readBytes())
        assertArrayEquals(before.second, backup.readBytes())
        backup.writeText("broken")
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(prefs()).state)
        assertEquals("broken", backup.readText())
        assertArrayEquals(before.first, primary.readBytes())
    }

    @Test fun ambiguousMalformedAndExternalEntityXmlNeverProduceAReportOrModifySource() {
        val rejected = listOf("", "<map>", "<wrong/>", "<map>\u0000</map>",
            "<map><string name=\"stacktrace\">a</string><string name=\"stacktrace\">b</string></map>",
            "<map><boolean name=\"stacktrace\" value=\"true\"/></map>",
            "<map><string name=\"stacktrace\"><nested/></string></map>",
            "<!DOCTYPE map [<!ENTITY x SYSTEM 'file:///synthetic-private'>]><map><string name=\"stacktrace\">&x;</string></map>")
        for (value in rejected) {
            val file = write(value)
            val result = readEmergencySavedCrashReport(prefs())
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
            assertNull(result.text)
            assertEquals(value, file.readText())
        }
        val file = write(xml("test"))
        val malformed = byteArrayOf(0xc3.toByte(), 0x28)
        file.writeBytes(malformed)
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(prefs()).state)
        assertArrayEquals(malformed, file.readBytes())
    }

    @Test fun limitsRejectInsteadOfTruncatingAndBlankDoesNotFabricateACrash() {
        for (value in listOf(" ".repeat(1_048_577), xml("x".repeat(MAX_CRASH_REPORT_LENGTH + 1)))) {
            val file = write(value)
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(prefs()).state)
            assertEquals(value, file.readText())
        }
        write(xml("x".repeat(MAX_CRASH_REPORT_LENGTH)))
        assertEquals(MAX_CRASH_REPORT_LENGTH, readEmergencySavedCrashReport(prefs()).text?.length)
        write(xml(" \n\t"))
        assertEquals(EmergencySavedCrashState.NOT_CAPTURED, readEmergencySavedCrashReport(prefs()).state)
        write("<map><boolean name=\"crashed\" value=\"true\"/></map>")
        assertEquals(EmergencySavedCrashState.NOT_CAPTURED, readEmergencySavedCrashReport(prefs()).state)
    }

    @Test fun symbolicLinksAndDirectoriesAreNotReadOrRemoved() {
        val target = temporary.newFile("external.xml").apply { writeText(xml("outside")) }
        prefs().mkdirs()
        val file = File(prefs(), "crash_handler.xml")
        Files.createSymbolicLink(file.toPath(), target.toPath())
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(prefs()).state)
        assertTrue(Files.isSymbolicLink(file.toPath()))
        assertEquals(xml("outside"), target.readText())
        Files.delete(file.toPath())
        assertTrue(file.mkdir())
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(prefs()).state)
        assertTrue(file.isDirectory)
        val alias = File(temporary.root, "alias")
        Files.createSymbolicLink(alias.toPath(), prefs().toPath())
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, readEmergencySavedCrashReport(alias).state)
    }

    @Test fun maximumReportWithFourXmlTailSpacesIsPreservedAndExportedWithoutTrimming() {
        val first = "SYNTHETIC_FIRST\n"
        val last = "\nSYNTHETIC_FINAL_CAUSE\n"
        val original = first + "x".repeat(MAX_CRASH_REPORT_LENGTH - first.length - last.length) + last
        val savedValue = original + "    "
        val source = write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" +
            "<map>\n    <string name=\"stacktrace\">" + original.replace("\n", "&#10;") +
            "    </string>\n    <boolean name=\"crashed\" value=\"true\" />\n</map>\n")
        val before = source.readBytes()

        val saved = readEmergencySavedCrashReport(prefs())

        assertEquals(EmergencySavedCrashState.CAPTURED, saved.state)
        assertEquals(savedValue, saved.text)
        assertEquals(MAX_CRASH_REPORT_LENGTH + 4, saved.text?.length)
        val full = formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_SUMMARY")
        val preview = formatEmergencyCrashDiagnostics(saved, "SYNTHETIC_SYSTEM_SUMMARY", includeRawFiles = false)
        assertTrue(full.contains(savedValue))
        assertTrue(preview.contains(savedValue))
        assertFalse(full.contains(EMERGENCY_RAW_CRASH_SECTION))
        val export = EmergencyCrashReportExport.fromDiagnostics(full, preview)
        val output = ByteArrayOutputStream()
        val receipt = export.saveVerified({ output }, { output.toByteArray().inputStream() })
        assertArrayEquals(full.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertEquals(output.size().toLong(), receipt.sizeBytes)
        assertArrayEquals(before, source.readBytes())
        // Ordinary saved-report export and the crash writer keep their original limit.
        assertThrows(IllegalArgumentException::class.java) { EmergencyCrashReportExport.fromSaved(savedValue) }
    }

    @Test fun tailAllowanceAcceptsOnlyBoundedAsciiXmlWhitespaceAndPreservesAllCharacters() {
        val original = "x".repeat(MAX_CRASH_REPORT_LENGTH)
        for (tail in listOf("", " ", "    ", " ".repeat(15), " ".repeat(16), " \t\r\n".repeat(4))) {
            val encodedTail = tail.replace("\t", "&#9;").replace("\r", "&#13;").replace("\n", "&#10;")
            val source = write(xml(original + encodedTail))
            val before = source.readBytes()
            val saved = readEmergencySavedCrashReport(prefs())
            assertEquals(EmergencySavedCrashState.CAPTURED, saved.state)
            assertEquals(original + tail, saved.text)
            assertTrue(formatEmergencyCrashDiagnostics(saved, "synthetic").contains(original + tail))
            assertArrayEquals(before, source.readBytes())
        }
    }

    @Test fun tailAllowanceRejectsNonWhitespaceAndOverflowWithoutChangingSource() {
        val original = "x".repeat(MAX_CRASH_REPORT_LENGTH)
        for (tail in listOf("x", "    x", " ".repeat(15) + "x", "\u00a0", "\u2003", " ".repeat(17))) {
            val source = write(xml(original + tail))
            val before = source.readBytes()
            val saved = readEmergencySavedCrashReport(prefs())
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, saved.state)
            assertNull(saved.text)
            val diagnostic = saved.diagnostics.single { it.source == "saved_primary" }
            assertEquals("parse_xml", diagnostic.stage)
            assertArrayEquals(before, Base64.getDecoder().decode(checkNotNull(diagnostic.rawBase64)))
            assertArrayEquals(before, source.readBytes())
            assertThrows(IllegalArgumentException::class.java) {
                formatEmergencyCrashDiagnostics(EmergencySavedCrashReport(EmergencySavedCrashState.CAPTURED,
                    "saved_primary", original + tail), "synthetic")
            }
        }
    }

    @Test fun invalidBackupDoesNotPromotePrimaryButKeepsItsIndependentStack() {
        val primary = write(xml("SYNTHETIC_PRIMARY\nCaused by: primary tail"))
        val backup = write("<map><string name=\"stacktrace\">incomplete", backup = true)
        val primaryBefore = primary.readBytes()
        val backupBefore = backup.readBytes()

        val result = readEmergencySavedCrashReport(prefs())

        assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
        assertEquals("none", result.source)
        assertNull(result.text)
        assertEquals(listOf("saved_backup", "saved_primary"), result.diagnostics.map { it.source })
        val candidate = result.diagnostics.single { it.source == "saved_primary" }
        assertEquals(EmergencySavedCrashState.CAPTURED, candidate.state)
        assertEquals("SYNTHETIC_PRIMARY\nCaused by: primary tail", candidate.text)
        assertEquals(sha256(primaryBefore), candidate.sha256)
        assertNull(candidate.rawBase64)
        val failed = result.diagnostics.single { it.source == "saved_backup" }
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, failed.state)
        assertArrayEquals(backupBefore, Base64.getDecoder().decode(checkNotNull(failed.rawBase64)))
        val report = formatEmergencyCrashDiagnostics(result, "synthetic exit summary")
        assertTrue(report.contains("saved_report_state=unavailable; source=none"))
        assertTrue(report.contains("[独立候选异常：saved_primary，未替代优先文件]\n${candidate.text}"))
        assertArrayEquals(primaryBefore, primary.readBytes())
        assertArrayEquals(backupBefore, backup.readBytes())
    }

    @Test fun stableMalformedAndUndecodableFilesPreserveExactRawBytesAndSha() {
        val samples = listOf(
            Triple("<map><string name=\"stacktrace\">synthetic & unfinished".toByteArray(Charsets.UTF_8),
                "parse_xml", "text_xml"),
            Triple(byteArrayOf(0xc3.toByte(), 0x28, 0xff.toByte()), "decode_utf8", "unclassified"),
            Triple(byteArrayOf(65, 66, 88, 0, 0xff.toByte()), "decode_utf8", "android_binary_xml"),
        )
        for ((bytes, stage, format) in samples) {
            val source = write("placeholder").apply { writeBytes(bytes) }
            val result = readEmergencySavedCrashReport(prefs())
            val diagnostic = result.diagnostics.single { it.source == "saved_primary" }
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
            assertNull(result.text)
            assertEquals(stage, diagnostic.stage)
            assertEquals(if (stage == "decode_utf8") "invalid_utf8" else "invalid_xml_or_report", diagnostic.reason)
            assertEquals(format, diagnostic.format)
            assertEquals(bytes.size.toLong(), diagnostic.bytes)
            assertEquals(sha256(bytes), diagnostic.sha256)
            assertNull(diagnostic.text)
            assertArrayEquals(bytes, Base64.getDecoder().decode(checkNotNull(diagnostic.rawBase64)))
            assertArrayEquals(bytes, source.readBytes())
        }
    }

    @Test fun rejectedLinksDirectoriesAndOversizedFilesNeverExposeRawBytes() {
        val outside = temporary.newFile("synthetic-outside.xml").apply { writeText(xml("outside")) }
        val outsideBefore = outside.readBytes()
        val linkedParent = temporary.newFolder("link-case")
        val link = File(linkedParent, "crash_handler.xml")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val directoryParent = temporary.newFolder("directory-case")
        val directory = File(directoryParent, "crash_handler.xml").apply { check(mkdir()) }
        val oversizedParent = temporary.newFolder("oversize-case")
        val oversized = File(oversizedParent, "crash_handler.xml").apply { writeBytes(ByteArray(1_048_577) { 65 }) }
        val oversizedBefore = oversized.readBytes()
        for ((parent, stage, reason) in listOf(
            Triple(linkedParent, "file_type", "not_regular_or_symlink"),
            Triple(directoryParent, "file_type", "not_regular_or_symlink"),
            Triple(oversizedParent, "file_size", "size_limit"),
        )) {
            val result = readEmergencySavedCrashReport(parent)
            val diagnostic = result.diagnostics.single { it.source == "saved_primary" }
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
            assertEquals(stage, diagnostic.stage)
            assertEquals(reason, diagnostic.reason)
            assertNull(diagnostic.rawBase64)
            assertNull(diagnostic.sha256)
            assertNull(diagnostic.text)
            assertFalse(formatEmergencyCrashDiagnostics(result, "synthetic").contains(EMERGENCY_RAW_CRASH_SECTION))
        }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(directory.isDirectory)
        assertArrayEquals(outsideBefore, outside.readBytes())
        assertArrayEquals(oversizedBefore, oversized.readBytes())
    }

    @Test fun filesystemAccessFailuresHaveNoRawBytesOrPrivateExceptionText() {
        val source = write(xml("SYNTHETIC_SAVED_REPORT"))
        val before = source.readBytes()
        // Inject failure at the filesystem boundary, without chmod/root assumptions or races.
        for ((failure, reason) in listOf(
            SecurityException("synthetic-private-security-detail") to "access_denied",
            AccessDeniedException("synthetic-private-denied-path") to "access_denied",
            IOException("synthetic-private-io-detail") to "io_error",
        )) {
            val inaccessible = object : File(prefs().path) {
                override fun toPath(): Path = throw failure
            }
            val result = readEmergencySavedCrashReport(inaccessible)
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
            assertEquals(2, result.diagnostics.size)
            result.diagnostics.forEach {
                assertEquals("parent_stat", it.stage)
                assertEquals(reason, it.reason)
                assertNull(it.bytes)
                assertNull(it.sha256)
                assertNull(it.text)
                assertNull(it.rawBase64)
            }
            val report = formatEmergencyCrashDiagnostics(result, "synthetic exit summary")
            assertFalse(report.contains(checkNotNull(failure.message)))
            assertFalse(report.contains(source.absolutePath))
            assertFalse(report.contains("SYNTHETIC_SAVED_REPORT"))
            assertFalse(report.contains(EMERGENCY_RAW_CRASH_SECTION))
            assertArrayEquals(before, source.readBytes())
        }
    }

    @Test fun rawSnapshotLimitIncludesExactBoundaryAndNeverExportsATruncatedPrefix() {
        for (size in listOf(196_608, 196_609)) {
            val bytes = ByteArray(size) { 65 }
            val source = write("placeholder").apply { writeBytes(bytes) }
            val result = readEmergencySavedCrashReport(prefs())
            val diagnostic = result.diagnostics.single { it.source == "saved_primary" }
            assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
            assertNull(result.text)
            assertEquals("parse_xml", diagnostic.stage)
            assertEquals(size.toLong(), diagnostic.bytes)
            assertEquals(sha256(bytes), diagnostic.sha256)
            if (size == 196_608) {
                assertArrayEquals(bytes, Base64.getDecoder().decode(checkNotNull(diagnostic.rawBase64)))
                assertTrue(formatEmergencyCrashDiagnostics(result, "synthetic").contains("raw_snapshot=included_base64"))
            } else {
                assertNull(diagnostic.rawBase64)
                val report = formatEmergencyCrashDiagnostics(result, "synthetic")
                assertTrue(report.contains("raw_snapshot=not_available_or_over_limit"))
                assertFalse(report.contains(EMERGENCY_RAW_CRASH_SECTION))
            }
            assertArrayEquals(bytes, source.readBytes())
        }
    }

    @Test fun backupAppearingBetweenCandidateReadsPreventsPrimaryPromotion() {
        val primary = write(xml("SYNTHETIC_PRIMARY"))
        val primaryBefore = primary.readBytes()
        val backup = File(prefs(), "crash_handler.xml.bak")
        val backupBytes = xml("SYNTHETIC_NEW_BACKUP").toByteArray(Charsets.UTF_8)
        var parentReads = 0
        val changingDirectory = object : File(prefs().path) {
            override fun toPath(): Path {
                parentReads++
                // The first candidate saw no backup; create it as the primary read starts.
                if (parentReads == 2) backup.writeBytes(backupBytes)
                return super.toPath()
            }
        }

        val result = readEmergencySavedCrashReport(changingDirectory)

        assertEquals(2, parentReads)
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, result.state)
        assertEquals("none", result.source)
        assertNull(result.text)
        val first = result.diagnostics.single { it.source == "saved_backup" }
        assertEquals(EmergencySavedCrashState.NOT_CAPTURED, first.state)
        assertEquals("missing", first.reason)
        val primaryDiagnostic = result.diagnostics.single { it.source == "saved_primary" }
        assertEquals(EmergencySavedCrashState.UNAVAILABLE, primaryDiagnostic.state)
        assertEquals("verify_priority", primaryDiagnostic.stage)
        assertEquals("source_changed", primaryDiagnostic.reason)
        assertNull(primaryDiagnostic.sha256)
        assertNull(primaryDiagnostic.text)
        assertNull(primaryDiagnostic.rawBase64)
        assertArrayEquals(primaryBefore, primary.readBytes())
        assertArrayEquals(backupBytes, backup.readBytes())
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
