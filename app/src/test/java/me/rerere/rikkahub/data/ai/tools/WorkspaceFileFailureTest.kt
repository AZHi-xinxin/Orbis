package me.rerere.rikkahub.data.ai.tools

import me.rerere.workspace.WorkspaceNativeDirectory
import me.rerere.workspace.WorkspaceNativeFiles
import me.rerere.workspace.WorkspaceNativeRead
import me.rerere.workspace.WorkspaceNativeStat
import me.rerere.workspace.WorkspaceWriteOutcomeUnknownException
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class WorkspaceFileFailureTest {
    @Test fun continuationByteReadKeepsUtf8CodeAndUsefulHint() {
        val disk = MemoryFile("甲乙😀丙丁")
        val original = disk.bytes.copyOf()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            disk.engine.readChunk(listOf("synthetic.txt"), offset = 1, maxBytes = 4)
        }
        assertEquals("workspace_offset_not_utf8_boundary", failure.message)
        val code = workspaceFailureCode("workspace_read_file", failure)
        assertEquals("workspace_offset_not_utf8_boundary", code)
        assertTrue(workspaceFailureHint(code).contains("next_offset_bytes"))
        assertArrayEquals(original, disk.bytes)
        assertEquals(0, disk.writes)
    }

    @Test fun returnedUtf8OffsetsStillReadWholeFileWithoutSplittingCharacters() {
        val text = "甲乙😀丙丁"
        val disk = MemoryFile(text)
        val result = StringBuilder()
        var offset = 0L
        var revision: String? = null
        do {
            val chunk = disk.engine.readChunk(listOf("synthetic.txt"), offset, 4, revision)
            assertTrue(chunk.nextOffsetBytes > offset)
            result.append(chunk.text)
            offset = chunk.nextOffsetBytes
            revision = chunk.revision
        } while (!chunk.eof)
        assertEquals(text, result.toString())
        assertEquals(0, disk.writes)
    }

    @Test fun missingEditTextIsExplicitAndStopsBeforeAtomicWrite() {
        val disk = MemoryFile("first line\nsecond line\nlast line")
        val original = disk.bytes.copyOf()
        val old = "not present"
        assertTrue(WorkspaceEditReplacers.all { it.findMatches(disk.text(), old, "new").isEmpty() })
        val failure = assertThrows(WorkspaceEditMatchException::class.java) {
            disk.engine.updateText(listOf("synthetic.txt")) { replaceText(it, old, "new", false).updated }
        }
        assertTrue(failure.message!!.startsWith("old_text was not found"))
        assertEquals(WorkspaceEditMatchFailure.NOT_FOUND, failure.failure)
        assertEquals("workspace_edit_text_not_found", workspaceFailureCode("workspace_edit_file", failure))
        assertEquals(false, workspaceFailureExecutionPerformed("workspace_edit_text_not_found"))
        assertTrue(workspaceFailureHint("workspace_edit_text_not_found").contains("本次未写入文件"))
        assertArrayEquals(original, disk.bytes)
        assertEquals(0, disk.writes)
    }

    @Test fun ambiguousEditIsNotIoAndDoesNotChooseAnOccurrence() {
        val disk = MemoryFile("item\nitem")
        val original = disk.bytes.copyOf()
        val failure = assertThrows(WorkspaceEditMatchException::class.java) {
            disk.engine.updateText(listOf("synthetic.txt")) { replaceText(it, "item", "changed", false).updated }
        }
        assertEquals(WorkspaceEditMatchFailure.AMBIGUOUS, failure.failure)
        assertTrue(failure.message!!.contains("2 locations"))
        assertEquals("workspace_edit_text_ambiguous", workspaceFailureCode("workspace_edit_file", failure))
        assertEquals(false, workspaceFailureExecutionPerformed("workspace_edit_text_ambiguous"))
        assertTrue(workspaceFailureHint("workspace_edit_text_ambiguous").contains("唯一定位"))
        assertArrayEquals(original, disk.bytes)
        assertEquals(0, disk.writes)
    }

    @Test fun tolerantAmbiguousMatchHasSameTypedRejection() {
        val failure = assertThrows(WorkspaceEditMatchException::class.java) {
            replaceText("    item\nother\n    item", "\titem", "changed", false)
        }
        assertEquals(WorkspaceEditMatchFailure.AMBIGUOUS, failure.failure)
        assertTrue(failure.message!!.contains("line_trimmed"))
        assertEquals("workspace_edit_text_ambiguous", workspaceFailureCode("workspace_request_write_access", failure))
    }

    @Test fun explicitlyRequestedReplaceAllStillWritesExactlyOnce() {
        val disk = MemoryFile("item\nitem")
        val result = disk.engine.updateText(listOf("synthetic.txt")) {
            val changed = replaceText(it, "item", "changed", true)
            assertEquals(2, changed.replacements)
            changed.updated
        }
        assertEquals("changed\nchanged", result.after)
        assertEquals(result.after, disk.text())
        assertEquals(1, disk.writes)
    }

    @Test fun unexpectedExceptionsRemainUnknownWithoutPrivateMessageLeakage() {
        val failure = IOException("fsync synthetic-private-file denied")
        val code = workspaceFailureCode("workspace_write_file", failure)
        assertEquals("workspace_file_io_failed", code)
        assertNull(workspaceFailureExecutionPerformed(code))
        assertFalse(workspaceFailureHint(code).contains("synthetic-private-file"))
        assertEquals(code, workspaceFailureCode("workspace_write_file", IllegalArgumentException("path must be absolute")))
        assertEquals(code, workspaceFailureCode("workspace_read_file", IOException("workspace_offset_not_utf8_boundary extra")))
        assertEquals(code, workspaceFailureCode("workspace_read_file", IOException("workspace_file_changed\nprivate")))
    }

    @Test fun committedButUnverifiedNeverBecomesNotPerformed() {
        val failure = WorkspaceWriteOutcomeUnknownException(IOException("synthetic verification failure"))
        val code = workspaceFailureCode("workspace_write_file", failure)
        assertEquals("workspace_write_committed_verification_unknown", code)
        assertNull(workspaceFailureExecutionPerformed(code))
        assertTrue(workspaceFailureHint(code).contains("写入已经提交"))
        assertTrue(workspaceFailureHint(code).contains("禁止自动重写"))
    }

    @Test fun existingMachineCodesAndKnownRejectionFlagsRemainStable() {
        for (code in listOf("workspace_file_exists", "workspace_atomic_create_unavailable", "workspace_file_changed", "workspace_native_open_failed")) {
            assertEquals(code, workspaceFailureCode("workspace_write_file", IOException(code)))
            assertNull(workspaceFailureExecutionPerformed(code))
        }
        for (code in listOf("workspace_write_text_required", "workspace_path_denied", "workspace_upload_read_only")) {
            assertEquals(code, workspaceFailureCode("workspace_write_file", IllegalArgumentException(code)))
            assertEquals(false, workspaceFailureExecutionPerformed(code))
        }
    }

    @Test fun shellFailureContractIsUnchanged() {
        assertEquals("workspace_shell_unavailable", workspaceFailureCode("workspace_shell", IOException("workspace_offset_not_utf8_boundary")))
        assertNull(workspaceFailureExecutionPerformed("workspace_shell_unavailable"))
    }

    /** In-memory native-directory implementation: no real user files, Android IO, shell or network. */
    private class MemoryFile(text: String) {
        var bytes = text.toByteArray(Charsets.UTF_8)
        var writes = 0
        private var revision = 1
        fun text() = bytes.toString(Charsets.UTF_8)
        private fun stat() = WorkspaceNativeStat(bytes.size.toLong(), 1, revision.toString())
        private val directory = object : WorkspaceNativeDirectory {
            override fun directory(name: String, create: Boolean): WorkspaceNativeDirectory = this
            override fun read(name: String): WorkspaceNativeRead = object : WorkspaceNativeRead {
                override fun stat() = this@MemoryFile.stat()
                override fun readAt(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
                override fun close() = Unit
            }
            override fun writeAtomic(name: String, bytes: ByteArray, overwrite: Boolean, expectedRevision: String?): WorkspaceNativeStat {
                require(overwrite)
                require(expectedRevision == null || expectedRevision == revision.toString())
                this@MemoryFile.bytes = bytes.copyOf()
                writes++
                revision++
                return stat()
            }
            override fun close() = Unit
        }
        val engine = WorkspaceNativeFiles(File("synthetic-only-unused-anchor")) { directory }
    }
}
