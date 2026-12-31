package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal enum class TemporaryFileKind {
    /** Aged single-file backup/import/verify temp files directly in cacheDir. */
    BACKUP_TRANSFER,
    /** Aged interrupted backup/import staging directories directly in cacheDir (e.g. backup-<digits>). */
    STAGING_DIRECTORY,
    /** Aged incomplete local auto-backup payloads in no_backup/automatic-versions with no matching .complete.json marker. */
    ORPHAN_LOCAL_BACKUP,
    /** Exact duplicate old repair .tar archives in cacheDir (always preserves at least one exact copy). */
    DUPLICATE_REPAIR,
}

internal data class TemporaryFileStamp(val name: String, val size: Long, val modified: Long, val key: String)
internal data class TemporaryFileCandidate(
    val stamp: TemporaryFileStamp,
    val kind: TemporaryFileKind,
    val keeper: TemporaryFileStamp? = null,
    val digest: String? = null,
    val entryCount: Int = 1,
)
internal data class TemporaryFilePreview(
    val root: String,
    val rootKey: String,
    val candidates: List<TemporaryFileCandidate>,
    val autoVersionsRoot: String? = null,
    val autoVersionsRootKey: String? = null,
) {
    fun bytes(kinds: Set<TemporaryFileKind>) = candidates.filter { it.kind in kinds }.sumOf { it.stamp.size }
    fun count(kinds: Set<TemporaryFileKind>) = candidates.count { it.kind in kinds }
}
internal data class TemporaryFileReceipt(val deleted: Int, val bytes: Long, val skipped: Int, val backupBusy: Boolean)

/**
 * Owns ONLY aged, app-generated temporary/orphan backup files directly inside [cacheDirectory]
 * and (when provided) incomplete orphaned local auto-backup payloads inside `[noBackupDirectory]/automatic-versions`.
 *
 * Strict safety invariants:
 * - Never follows symbolic links (neither root nor children); fail-closed on root substitution.
 * - Requires age >= 24 hours (for staging directories, checks the newest timestamp across all descendants).
 * - Requires [canClean] (no active backup running) before every deletion.
 * - For `ORPHAN_LOCAL_BACKUP`, ONLY matches exact `orbis_v1_<uuid>.payload` with NO sibling
 *   `orbis_v1_<uuid>.complete.json` (re-verified right before deletion) and `writing-<digits>.tmp`.
 *   Valid completed local auto-backups are NEVER eligible.
 */
internal class TemporaryFileCleanup(
    cacheDirectory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val canClean: () -> Boolean = { true },
    noBackupDirectory: File? = null,
) {
    private val inputRoot = cacheDirectory.toPath()
    private val root = cacheDirectory.canonicalFile.toPath()
    private val inputNoBackupRoot = noBackupDirectory?.toPath()
    private val autoVersionsDir: Path? = noBackupDirectory?.let { File(it, AUTOMATIC_VERSIONS_DIR).toPath() }

    fun scan(checkCancelled: () -> Unit = {}): TemporaryFilePreview {
        val key = rootKey()
        val regularFiles = mutableListOf<TemporaryFileStamp>()
        val stagingDirs = mutableListOf<Pair<TemporaryFileStamp, Int>>()

        Files.newDirectoryStream(root).use { entries ->
            var visited = 0
            for (path in entries) {
                checkCancelled()
                if (++visited > 10_000) error("临时文件过多，本次未生成清理清单。")
                val name = path.fileName.toString()
                when {
                    temporary.matches(name) || repair.matches(name) -> {
                        stampRegular(root, name)?.takeIf(::aged)?.let(regularFiles::add)
                    }
                    stagingDir.matches(name) -> {
                        stampStagingDirectory(name, checkCancelled)?.takeIf { aged(it.first) }?.let(stagingDirs::add)
                    }
                }
            }
        }

        val candidates = mutableListOf<TemporaryFileCandidate>()
        candidates += regularFiles.filter { temporary.matches(it.name) }
            .map { TemporaryFileCandidate(it, TemporaryFileKind.BACKUP_TRANSFER) }
        candidates += stagingDirs.map { (stamp, count) ->
            TemporaryFileCandidate(stamp, TemporaryFileKind.STAGING_DIRECTORY, entryCount = count)
        }

        // Only hash same-size old repair archives. Unique recovery copies are never candidates.
        for (sameSize in regularFiles.filter { repair.matches(it.name) }.groupBy { it.size }.values) {
            if (sameSize.size < 2) continue
            val byDigest = sameSize.mapNotNull { file ->
                checkCancelled()
                digest(file, checkCancelled)?.let { it to file }
            }.groupBy({ it.first }, { it.second })
            for ((hash, copies) in byDigest) {
                val ordered = copies.sortedWith(compareBy<TemporaryFileStamp> { it.modified }.thenBy { it.name })
                val keep = ordered.first()
                for (extra in ordered.drop(1)) {
                    // Two links to one inode are not extra storage; never promise that space.
                    if (extra.key != keep.key) candidates += TemporaryFileCandidate(
                        extra,
                        TemporaryFileKind.DUPLICATE_REPAIR,
                        keep,
                        hash,
                    )
                }
            }
        }

        // Scan no_backup/automatic-versions for aged orphaned .payload (no .complete.json) & writing-*.tmp
        var resolvedAutoRoot: String? = null
        var resolvedAutoKey: String? = null
        val autoInfo = resolveAutoVersionsRoot()
        if (autoInfo != null) {
            val (autoPath, autoKey) = autoInfo
            resolvedAutoRoot = autoPath.toString()
            resolvedAutoKey = autoKey
            val completeIds = hashSetOf<String>()
            val orphanCandidates = mutableListOf<TemporaryFileStamp>()
            Files.newDirectoryStream(autoPath).use { entries ->
                var visited = 0
                for (path in entries) {
                    checkCancelled()
                    if (++visited > 10_000) break
                    val name = path.fileName.toString()
                    val markerMatch = completeMarker.matchEntire(name)
                    if (markerMatch != null) {
                        val attrs = runCatching {
                            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        }.getOrNull()
                        if (attrs != null && attrs.isRegularFile && !attrs.isSymbolicLink && attrs.size() > 0L) {
                            completeIds += markerMatch.groupValues[1]
                        }
                        continue
                    }
                    if (orphanPayload.matches(name) || localWritingTemp.matches(name)) {
                        stampRegular(autoPath, name)?.takeIf(::aged)?.let(orphanCandidates::add)
                    }
                }
            }
            for (item in orphanCandidates) {
                val payloadMatch = orphanPayload.matchEntire(item.name)
                if (payloadMatch != null) {
                    val id = payloadMatch.groupValues[1]
                    if (id in completeIds) continue
                    // Double-check marker absence directly on disk before proposing as orphan.
                    if (Files.exists(autoPath.resolve("orbis_v1_${id}.complete.json"), NOFOLLOW_LINKS)) continue
                }
                candidates += TemporaryFileCandidate(item, TemporaryFileKind.ORPHAN_LOCAL_BACKUP)
            }
            check(resolveAutoVersionsRoot()?.second == autoKey) { "自动存档目录已变化，请重新扫描。" }
        }

        check(rootKey() == key) { "缓存目录已变化，请重新扫描。" }
        return TemporaryFilePreview(
            root = root.toString(),
            rootKey = key,
            candidates = candidates.sortedWith(compareBy<TemporaryFileCandidate> { it.kind.ordinal }.thenBy { it.stamp.name }),
            autoVersionsRoot = resolvedAutoRoot,
            autoVersionsRootKey = resolvedAutoKey,
        )
    }

    /** Delete exactly the approved snapshot, never files appearing after the preview. */
    fun clean(preview: TemporaryFilePreview, kinds: Set<TemporaryFileKind>, checkCancelled: () -> Unit = {}): TemporaryFileReceipt {
        require(preview.root == root.toString() && preview.rootKey == rootKey()) { "清理目录已变化，请重新扫描。" }
        val selected = preview.candidates.filter { it.kind in kinds }
        var deleted = 0
        var bytes = 0L
        var skipped = 0
        for ((index, candidate) in selected.withIndex()) {
            checkCancelled()
            if (!canClean()) return TemporaryFileReceipt(deleted, bytes, skipped + selected.size - index, true)
            val original = candidate.stamp
            when (candidate.kind) {
                TemporaryFileKind.BACKUP_TRANSFER -> {
                    if (!temporary.matches(original.name) || !aged(original) || stampRegular(root, original.name) != original) {
                        skipped++; continue
                    }
                    checkCancelled()
                    if (!canClean()) return TemporaryFileReceipt(deleted, bytes, skipped + selected.size - index, true)
                    if (rootKey() != preview.rootKey || stampRegular(root, original.name) != original) {
                        skipped++; continue
                    }
                    try {
                        if (Files.deleteIfExists(root.resolve(original.name))) { deleted++; bytes += original.size }
                        else skipped++
                    } catch (_: java.io.IOException) { skipped++ }
                }

                TemporaryFileKind.DUPLICATE_REPAIR -> {
                    if (!repair.matches(original.name) || !aged(original) || stampRegular(root, original.name) != original) {
                        skipped++; continue
                    }
                    val keep = candidate.keeper
                    if (keep == null || keep.name == original.name || !repair.matches(keep.name) ||
                        keep.key == original.key || candidate.digest == null ||
                        digest(keep, checkCancelled) != candidate.digest ||
                        digest(original, checkCancelled) != candidate.digest || stampRegular(root, keep.name) != keep
                    ) {
                        skipped++; continue
                    }
                    checkCancelled()
                    if (!canClean()) return TemporaryFileReceipt(deleted, bytes, skipped + selected.size - index, true)
                    if (rootKey() != preview.rootKey || stampRegular(root, original.name) != original) {
                        skipped++; continue
                    }
                    try {
                        if (Files.deleteIfExists(root.resolve(original.name))) { deleted++; bytes += original.size }
                        else skipped++
                    } catch (_: java.io.IOException) { skipped++ }
                }

                TemporaryFileKind.STAGING_DIRECTORY -> {
                    if (!stagingDir.matches(original.name) || !aged(original)) { skipped++; continue }
                    val current = stampStagingDirectory(original.name, checkCancelled)
                    if (current == null || current.first != original) { skipped++; continue }
                    checkCancelled()
                    if (!canClean()) return TemporaryFileReceipt(deleted, bytes, skipped + selected.size - index, true)
                    if (rootKey() != preview.rootKey) { skipped++; continue }
                    val removedBytes = deleteStagingDirectorySafe(root.resolve(original.name), original.key, checkCancelled)
                    if (removedBytes != null) {
                        deleted++
                        bytes += removedBytes
                    } else {
                        skipped++
                    }
                }

                TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> {
                    val autoInfo = resolveAutoVersionsRoot()
                    if (autoInfo == null || preview.autoVersionsRoot == null || preview.autoVersionsRootKey == null ||
                        autoInfo.first.toString() != preview.autoVersionsRoot || autoInfo.second != preview.autoVersionsRootKey
                    ) {
                        skipped++; continue
                    }
                    val autoPath = autoInfo.first
                    val payloadMatch = orphanPayload.matchEntire(original.name)
                    val isAllowedName = payloadMatch != null || localWritingTemp.matches(original.name)
                    if (!isAllowedName || !aged(original) || stampRegular(autoPath, original.name) != original) {
                        skipped++; continue
                    }
                    if (payloadMatch != null) {
                        val id = payloadMatch.groupValues[1]
                        if (Files.exists(autoPath.resolve("orbis_v1_${id}.complete.json"), NOFOLLOW_LINKS)) {
                            skipped++; continue
                        }
                    }
                    checkCancelled()
                    if (!canClean()) return TemporaryFileReceipt(deleted, bytes, skipped + selected.size - index, true)
                    val liveAuto = resolveAutoVersionsRoot()
                    if (liveAuto == null || liveAuto.second != preview.autoVersionsRootKey ||
                        stampRegular(autoPath, original.name) != original
                    ) {
                        skipped++; continue
                    }
                    if (payloadMatch != null && Files.exists(autoPath.resolve("orbis_v1_${payloadMatch.groupValues[1]}.complete.json"), NOFOLLOW_LINKS)) {
                        skipped++; continue
                    }
                    try {
                        if (Files.deleteIfExists(autoPath.resolve(original.name))) { deleted++; bytes += original.size }
                        else skipped++
                    } catch (_: java.io.IOException) { skipped++ }
                }
            }
        }
        return TemporaryFileReceipt(deleted, bytes, skipped, false)
    }

    /**
     * Post-backup self-healing sweep: silently removes only 24h+ aged temporary backup artifacts,
     * staging directories, and orphaned incomplete local payloads. Never touches complete backups.
     */
    fun sweepAgedBackupResidue(checkCancelled: () -> Unit = {}): TemporaryFileReceipt {
        val preview = scan(checkCancelled)
        val autoKinds = setOf(
            TemporaryFileKind.BACKUP_TRANSFER,
            TemporaryFileKind.STAGING_DIRECTORY,
            TemporaryFileKind.ORPHAN_LOCAL_BACKUP,
        )
        if (preview.count(autoKinds) == 0) return TemporaryFileReceipt(0, 0L, 0, false)
        return clean(preview, autoKinds, checkCancelled)
    }

    private fun rootKey(): String {
        check(!Files.isSymbolicLink(inputRoot)) { "缓存目录异常，未清理。" }
        val attributes = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attributes.isDirectory && !attributes.isSymbolicLink) { "缓存目录异常，未清理。" }
        return checkNotNull(attributes.fileKey()) { "无法核对缓存目录身份，未清理。" }.toString()
    }

    private fun resolveAutoVersionsRoot(): Pair<Path, String>? {
        val nbInput = inputNoBackupRoot ?: return null
        val dir = autoVersionsDir ?: return null
        if (Files.isSymbolicLink(nbInput) || !Files.exists(dir, NOFOLLOW_LINKS) || Files.isSymbolicLink(dir)) return null
        return runCatching {
            val canonical = dir.toFile().canonicalFile.toPath()
            val attributes = Files.readAttributes(canonical, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.isSymbolicLink) return null
            val key = attributes.fileKey()?.toString() ?: return null
            canonical to key
        }.getOrNull()
    }

    private fun aged(file: TemporaryFileStamp) = file.size > 0 && file.modified > 0 &&
        file.modified <= now() - TimeUnit.HOURS.toMillis(24)

    private fun stampRegular(baseDir: Path, name: String): TemporaryFileStamp? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name in setOf(".", "..")) return null
        return try {
            val attributes = Files.readAttributes(baseDir.resolve(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.isSymbolicLink || attributes.fileKey() == null) null
            else TemporaryFileStamp(name, attributes.size(), attributes.lastModifiedTime().toMillis(), attributes.fileKey().toString())
        } catch (_: java.io.IOException) { null }
    }

    private fun stampStagingDirectory(name: String, checkCancelled: () -> Unit): Pair<TemporaryFileStamp, Int>? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name in setOf(".", "..")) return null
        val dirPath = root.resolve(name)
        val rootAttrs = try {
            Files.readAttributes(dirPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: java.io.IOException) { return null }
        if (!rootAttrs.isDirectory || rootAttrs.isSymbolicLink || rootAttrs.fileKey() == null) return null

        var totalBytes = 0L
        var fileCount = 0
        var newestModified = rootAttrs.lastModifiedTime().toMillis()
        var visited = 0
        val stack = ArrayDeque<Path>()
        stack.add(dirPath)
        while (stack.isNotEmpty()) {
            checkCancelled()
            val current = stack.removeLast()
            val attrs = try {
                Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: java.io.IOException) { return null }
            if (attrs.isSymbolicLink) return null
            val mtime = attrs.lastModifiedTime().toMillis()
            if (mtime > newestModified) newestModified = mtime
            if (attrs.isRegularFile) {
                totalBytes += attrs.size().coerceAtLeast(0L)
                fileCount++
            } else if (attrs.isDirectory) {
                try {
                    Files.newDirectoryStream(current).use { children ->
                        for (child in children) {
                            if (++visited > MAX_STAGING_ENTRIES) return null
                            stack.add(child)
                        }
                    }
                } catch (_: java.io.IOException) { return null }
            } else {
                return null
            }
        }
        val stamp = TemporaryFileStamp(
            name = name,
            size = totalBytes,
            modified = newestModified,
            key = rootAttrs.fileKey().toString(),
        )
        return stamp to fileCount.coerceAtLeast(1)
    }

    private fun deleteStagingDirectorySafe(dirPath: Path, expectedKey: String, checkCancelled: () -> Unit): Long? {
        val rootAttrs = try {
            Files.readAttributes(dirPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: java.io.IOException) { return null }
        if (!rootAttrs.isDirectory || rootAttrs.isSymbolicLink || rootAttrs.fileKey()?.toString() != expectedKey) return null

        val postOrder = mutableListOf<Path>()
        val stack = ArrayDeque<Path>()
        stack.add(dirPath)
        var visited = 0
        while (stack.isNotEmpty()) {
            checkCancelled()
            val current = stack.removeLast()
            val attrs = try {
                Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: java.io.IOException) { return null }
            if (attrs.isSymbolicLink) return null
            postOrder.add(current)
            if (attrs.isDirectory) {
                try {
                    Files.newDirectoryStream(current).use { children ->
                        for (child in children) {
                            if (++visited > MAX_STAGING_ENTRIES) return null
                            stack.add(child)
                        }
                    }
                } catch (_: java.io.IOException) { return null }
            }
        }

        var freedBytes = 0L
        var allDeleted = true
        for (i in postOrder.indices.reversed()) {
            checkCancelled()
            val target = postOrder[i]
            val attrs = runCatching {
                Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            }.getOrNull() ?: continue
            if (attrs.isSymbolicLink) { allDeleted = false; continue }
            val size = if (attrs.isRegularFile) attrs.size().coerceAtLeast(0L) else 0L
            try {
                if (Files.deleteIfExists(target)) freedBytes += size
            } catch (_: java.io.IOException) {
                allDeleted = false
            }
        }
        return if (allDeleted || !Files.exists(dirPath, NOFOLLOW_LINKS)) freedBytes else null
    }

    private fun digest(file: TemporaryFileStamp, checkCancelled: () -> Unit): String? {
        if (stampRegular(root, file.name) != file) return null
        val hash = MessageDigest.getInstance("SHA-256")
        try {
            FileChannel.open(root.resolve(file.name), READ, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.allocate(64 * 1024)
                var total = 0L
                while (true) {
                    checkCancelled()
                    buffer.clear()
                    val read = channel.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > file.size) return null
                    buffer.flip(); hash.update(buffer)
                }
            }
        } catch (_: java.io.IOException) { return null }
        if (stampRegular(root, file.name) != file) return null
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    internal companion object {
        const val AUTOMATIC_VERSIONS_DIR = "automatic-versions"
        private const val MAX_STAGING_ENTRIES = 5_000
        val temporary = Regex(
            "(?:backup_[0-9]{8}_[0-9]{6}_[0-9]+\\.zip" +
                "|(?:portable-backup|restore|version-restore|checkpoint-recovery|orbis-rikka-import|orbis-extract|webdav-check)-[0-9]+\\.zip" +
                "|(?:orbis-overwrite|orbis-version|orbis-version-check)-[0-9]+\\.tmp" +
                "|orbis-(?:operit|claude|chatgpt|universal)-[0-9]+\\.json" +
                "|deepseek-import-[0-9]+\\.[A-Za-z0-9]{1,8}" +
                "|temp_restore_[0-9]+\\.zip)"
        )
        val stagingDir = Regex("(?:backup|rikka-chats)-[0-9]+")
        val repair = Regex("orbis-stage[0-9]+-backup(?:-[A-Za-z0-9._-]+)?\\.tar")
        val orphanPayload = Regex("orbis_v1_([a-f0-9-]{36})\\.payload")
        val completeMarker = Regex("orbis_v1_([a-f0-9-]{36})\\.complete\\.json")
        val localWritingTemp = Regex("writing-[0-9]+\\.tmp")
    }
}
