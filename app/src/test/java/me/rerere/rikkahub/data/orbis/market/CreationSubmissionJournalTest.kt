package me.rerere.rikkahub.data.orbis.market

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CreationSubmissionJournalTest {
    private val account = "11111111-1111-4111-8111-111111111111"
    private fun fixture(block: (File, File) -> Unit) {
        val directory = Files.createTempDirectory("creation-journal-test").toFile().canonicalFile
        try { val source = File(directory, "source.zip").apply { writeBytes("synthetic public package".toByteArray()) }; block(directory, source) }
        finally { directory.deleteRecursively() }
    }
    @Test fun unknownResultReopensSameAccountKeyAndExactBytes() = fixture { directory, source ->
        val root = File(directory, account)
        val first = CreationSubmissionJournal(root, account)
        val request = first.begin(source, creationFileSha(source), "合成示例", "theme", "human:$account", null, null)
        source.writeText("changed original source")
        val reopened = CreationSubmissionJournal(root, account)
        assertEquals(request, reopened.pending())
        assertEquals("synthetic public package", reopened.packageFile(request).readText())
        assertThrows(IllegalStateException::class.java) { reopened.begin(source, creationFileSha(source), "重复", "theme", "human:$account", null, null) }
        assertThrows(IllegalStateException::class.java) { reopened.clearRejected() }
        val result = buildJsonObject { put("package_sha256", request.ms("sha256")); put("status", "pending") }
        reopened.finish(request, result)
        assertNull(reopened.pending())
        assertEquals(result, Json.parseToJsonElement(File(root, "last-result.json").readText()))
    }
    @Test fun otherAccountCannotSeeOrSubmitOriginalPendingOperation() = fixture { directory, source ->
        val firstRoot = File(directory, account)
        val first = CreationSubmissionJournal(firstRoot, account)
        val operation = first.begin(source, creationFileSha(source), "作品", "plugin", "human:$account", null, null)
        val other = "22222222-2222-4222-8222-222222222222"
        assertThrows(IllegalStateException::class.java) { CreationSubmissionJournal(firstRoot, other).pending() }
        val isolated = CreationSubmissionJournal(File(directory, other), other)
        assertNull(isolated.pending())
        assertThrows(IllegalStateException::class.java) { isolated.packageFile(operation) }
        assertEquals(operation, first.pending())
    }
    @Test fun changedDurablePackageCannotRetryUnderOriginalKey() = fixture { directory, source ->
        val journal = CreationSubmissionJournal(File(directory, account), account)
        val operation = journal.begin(source, creationFileSha(source), "作品", "sticker", "human:$account", null, null)
        journal.packageFile(operation).writeText("tampered")
        assertThrows(IllegalStateException::class.java) { journal.packageFile(operation) }
        assertEquals(operation, journal.pending())
    }
    @Test fun definitiveRejectionCanBeAcknowledgedButUnknownCannot() = fixture { directory, source ->
        val journal = CreationSubmissionJournal(File(directory, account), account)
        val operation = journal.begin(source, creationFileSha(source), "作品", "sticker", "human:$account", null, null)
        journal.reject(operation, "文件校验失败")
        val restored = CreationSubmissionJournal(File(directory, account), account)
        assertEquals("rejected", restored.pending()!!.ms("status"))
        restored.clearRejected(); assertNull(restored.pending())
    }
    @Test fun journalRejectsSymlinkTargetWithoutTouchingOutsideFile() = fixture { directory, source ->
        val root = File(directory, account).apply { mkdirs() }
        val outside = File(directory, "outside.json").apply { writeText("keep") }
        Files.createSymbolicLink(File(root, "pending.json").toPath(), outside.toPath())
        assertThrows(IllegalStateException::class.java) { CreationSubmissionJournal(root, account).pending() }
        assertEquals("keep", outside.readText())
    }
}
