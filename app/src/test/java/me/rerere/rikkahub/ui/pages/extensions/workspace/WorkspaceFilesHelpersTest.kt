package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class WorkspaceFilesHelpersTest {

    @Test
    fun formatWorkspaceMetaLineAlwaysShowsSizeAndModifiedTime() {
        val file = WorkspaceFileEntry(
            path = "very/deeply/nested/folder/structure/my-long-document-name-final-v2.pdf",
            name = "my-long-document-name-final-v2.pdf",
            isDirectory = false,
            sizeBytes = 2048L,
            updatedAt = 1_767_052_800_000L, // 2025-12-30 00:00 UTC
        )
        val line = formatWorkspaceMetaLine(file, ZoneOffset.UTC)
        assertTrue(line.contains("KB") || line.contains("2"))
        assertTrue(line.contains("2025-12-30 00:00"))
        assertFalse("Meta line must not start with long path", line.contains("very/deeply"))

        val dir = WorkspaceFileEntry(
            path = "notes",
            name = "notes",
            isDirectory = true,
            sizeBytes = 0L,
            updatedAt = 1_767_052_800_000L,
        )
        assertEquals("文件夹 · 2025-12-30 00:00", formatWorkspaceMetaLine(dir, ZoneOffset.UTC))

        val noTimestamp = file.copy(updatedAt = 0L)
        assertFalse(formatWorkspaceMetaLine(noTimestamp, ZoneOffset.UTC).contains("·"))
    }

    @Test
    fun sanitizeImportFileNameStripsPathSegmentsAndRejectsDotNames() {
        assertEquals("report.txt", sanitizeImportFileName("folder/sub/report.txt", 1))
        assertEquals("photo.png", sanitizeImportFileName("C:\\Users\\demo\\photo.png", 2))
        assertEquals("imported_file_3", sanitizeImportFileName("..", 3))
        assertEquals("imported_file_4", sanitizeImportFileName("   ", 4))
    }

    @Test
    fun searchWorkspaceFilesFindsNestedMatchesAndRanksExactNameFirst() = runBlocking {
        val tree = mapOf(
            "" to listOf(
                WorkspaceFileEntry("docs", "docs", true, 0L, 100L),
                WorkspaceFileEntry("readme.md", "readme.md", false, 50L, 100L),
            ),
            "docs" to listOf(
                WorkspaceFileEntry("docs/sub", "sub", true, 0L, 100L),
                WorkspaceFileEntry("docs/api_notes.md", "api_notes.md", false, 120L, 200L),
            ),
            "docs/sub" to listOf(
                WorkspaceFileEntry("docs/sub/notes", "notes", false, 80L, 300L),
                WorkspaceFileEntry("docs/sub/notes_draft.txt", "notes_draft.txt", false, 90L, 300L),
            ),
        )

        val result = searchWorkspaceFiles(
            startPath = "",
            query = "notes",
            listDir = { path -> tree[path].orEmpty() },
        )
        assertFalse(result.truncated)
        assertEquals(listOf("docs/sub/notes", "docs/sub/notes_draft.txt", "docs/api_notes.md"), result.entries.map { it.path })

        val multiToken = searchWorkspaceFiles(
            startPath = "",
            query = "docs draft",
            listDir = { path -> tree[path].orEmpty() },
        )
        assertEquals(listOf("docs/sub/notes_draft.txt"), multiToken.entries.map { it.path })
    }

    @Test
    fun searchWorkspaceFilesRespectsMaxResultsBound() = runBlocking {
        val many = (1..20).map { i ->
            WorkspaceFileEntry("item_$i.txt", "item_$i.txt", false, 10L, 100L)
        }
        val result = searchWorkspaceFiles(
            startPath = "",
            query = "item",
            maxResults = 5,
            listDir = { if (it.isEmpty()) many else emptyList() },
        )
        assertEquals(5, result.entries.size)
        assertTrue(result.truncated)
    }
}
