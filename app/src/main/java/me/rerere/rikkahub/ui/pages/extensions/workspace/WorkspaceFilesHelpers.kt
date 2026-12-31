package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.workspace.WorkspaceFileEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val WORKSPACE_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal data class WorkspaceSearchResult(
    val entries: List<WorkspaceFileEntry>,
    val truncated: Boolean,
    val scannedDirs: Int,
)

internal fun formatWorkspaceUpdatedAt(
    updatedAtMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    if (updatedAtMillis <= 0L) return ""
    return runCatching {
        WORKSPACE_TIME_FORMATTER.format(Instant.ofEpochMilli(updatedAtMillis).atZone(zoneId))
    }.getOrDefault("")
}

internal fun formatWorkspaceMetaLine(
    entry: WorkspaceFileEntry,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val primary = if (entry.isDirectory) "文件夹" else entry.sizeBytes.fileSizeToString()
    val time = formatWorkspaceUpdatedAt(entry.updatedAt, zoneId)
    return if (time.isNotEmpty()) "$primary · $time" else primary
}

internal fun sanitizeImportFileName(rawName: String?, fallbackIndex: Int = 1): String {
    val base = rawName
        ?.replace('\\', '/')
        ?.substringAfterLast('/')
        ?.trim()
        ?.filterNot { it.code < 0x20 }
        .orEmpty()
    if (base.isEmpty() || base == "." || base == "..") {
        return "imported_file_$fallbackIndex"
    }
    return base
}

internal fun matchesWorkspaceQuery(entry: WorkspaceFileEntry, tokens: List<String>): Boolean {
    if (tokens.isEmpty()) return true
    val nameLower = entry.name.lowercase()
    val pathLower = entry.path.lowercase()
    return tokens.all { token -> token in nameLower || token in pathLower }
}

internal suspend fun searchWorkspaceFiles(
    startPath: String,
    query: String,
    maxResults: Int = 200,
    maxVisitedDirs: Int = 500,
    listDir: suspend (String) -> List<WorkspaceFileEntry>,
): WorkspaceSearchResult {
    val normalized = query.trim().lowercase()
    if (normalized.isEmpty()) {
        return WorkspaceSearchResult(emptyList(), truncated = false, scannedDirs = 0)
    }
    val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val queue = ArrayDeque<String>()
    val visited = HashSet<String>()
    val matches = mutableListOf<WorkspaceFileEntry>()
    var truncated = false
    var scannedDirs = 0

    queue.addLast(startPath)
    visited.add(startPath)

    while (queue.isNotEmpty()) {
        if (scannedDirs >= maxVisitedDirs) {
            truncated = true
            break
        }
        val dir = queue.removeFirst()
        scannedDirs++
        val children = runCatching { listDir(dir) }.getOrDefault(emptyList())
        for (entry in children) {
            if (matchesWorkspaceQuery(entry, tokens)) {
                if (matches.size < maxResults) {
                    matches.add(entry)
                } else {
                    truncated = true
                }
            }
            if (entry.isDirectory && visited.add(entry.path)) {
                queue.addLast(entry.path)
            }
        }
        if (matches.size >= maxResults && queue.isNotEmpty()) {
            truncated = true
            break
        }
    }

    val sorted = matches.sortedWith(
        compareBy<WorkspaceFileEntry>(
            { entry ->
                val lower = entry.name.lowercase()
                when {
                    lower == normalized -> 0
                    lower.startsWith(normalized) -> 1
                    normalized in lower -> 2
                    else -> 3
                }
            },
            { !it.isDirectory },
            { it.path.lowercase() },
        )
    )
    return WorkspaceSearchResult(
        entries = sorted,
        truncated = truncated,
        scannedDirs = scannedDirs,
    )
}
