package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import java.util.PriorityQueue

internal enum class StorageSafetyTier {
    /** Aged app-generated temporary/staging/orphan/repair files verified by [TemporaryFileCleanup]: directly cleanable now. */
    SAFE_CACHE,
    /** User media/attachments & general runtime caches: manageable individually or via existing attachment clean. */
    MANAGED_MEDIA,
    /** Chat databases, memories, stickers, character packs, themes, valid auto-backups & workspaces: display-only here, never bulk-deleted. */
    CORE_PROTECTED,
}

internal data class StorageCategoryUsage(
    val id: String,
    val title: String,
    val description: String,
    val tier: StorageSafetyTier,
    val bytes: Long,
    val fileCount: Int,
)

internal data class LargestAttachmentEntry(
    val relativePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val locked: Boolean,
)

internal data class OrbisStorageBreakdown(
    val categories: List<StorageCategoryUsage>,
    val totalBytes: Long,
    val largestUploads: List<LargestAttachmentEntry>,
    val truncated: Boolean,
)

private val AUDIO_FILE_EXTENSIONS = setOf("m4a", "mp3", "wav", "ogg", "opus", "aac", "flac", "amr", "3gp")

private fun File.isLikelyAudioFile(): Boolean = extension.lowercase() in AUDIO_FILE_EXTENSIONS

/**
 * Pure read-only storage usage breakdown across app-private directories.
 * - Never modifies files, never follows symlinks, and enforces a strict [maxVisitedEntries] cap.
 * - Green `SAFE_CACHE` counts ONLY files & staging dirs actually eligible in [TemporaryFileCleanup.scan]
 *   (24h+ recognized backup/import temp files, interrupted staging dirs, orphaned incomplete local payloads,
 *   and duplicate repair tars); remaining cacheDir bytes are shown separately as runtime cache.
 * - Valid completed local auto-backups (`no_backup/automatic-versions`) and AI workspaces (`files/workspaces`)
 *   are reported as dedicated categories when present, with workspaces scanned last under a separate cap so
 *   Linux rootfs files never truncate core directory accounting.
 * - Voice notes stored inside `filesDir/upload/` (identified by [audioUploadRelativePaths] or audio extension)
 *   are counted once under `voice_audio` rather than double-counted under chat attachments; non-audio `.json`
 *   settings inside `orbis-voice*` directories stay in `chat_db_core`.
 * - Top-[topUploadLimit] largest non-audio uploads are tracked in a bounded min-heap during traversal.
 */
internal fun scanOrbisStorageBreakdown(
    filesDir: File,
    cacheDir: File,
    noBackupFilesDir: File? = null,
    databasesDir: File? = null,
    lockedRelativePaths: Set<String> = emptySet(),
    audioUploadRelativePaths: Set<String> = emptySet(),
    nowMs: Long = System.currentTimeMillis(),
    maxVisitedEntries: Int = 25_000,
    topUploadLimit: Int = 5,
): OrbisStorageBreakdown {
    var visited = 0
    var truncated = false
    val seenRoots = mutableSetOf<String>()

    fun walkFiles(dir: File?, excludedCanonicalPaths: Set<String> = emptySet(), onFile: (File) -> Unit) {
        if (dir == null || !dir.exists() || Files.isSymbolicLink(dir.toPath())) return
        val canonical = runCatching { dir.canonicalFile }.getOrNull() ?: return
        if (canonical.path in excludedCanonicalPaths) return
        if (!seenRoots.add(canonical.path)) return
        val stack = ArrayDeque<File>()
        stack.add(canonical)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val path = current.toPath()
            if (Files.isSymbolicLink(path)) continue
            if (current.isDirectory && current != canonical) {
                val childCanonical = runCatching { current.canonicalPath }.getOrNull()
                if (childCanonical == null || childCanonical in seenRoots || childCanonical in excludedCanonicalPaths) continue
            }
            if (++visited > maxVisitedEntries) {
                truncated = true
                break
            }
            if (current.isFile) {
                onFile(current)
            } else if (current.isDirectory) {
                val children = current.listFiles() ?: continue
                for (child in children) {
                    stack.add(child)
                }
            }
        }
    }

    fun walkStats(dir: File?, excludedCanonicalPaths: Set<String> = emptySet()): Pair<Long, Int> {
        var bytes = 0L
        var count = 0
        walkFiles(dir, excludedCanonicalPaths) { file ->
            bytes += file.length().coerceAtLeast(0L)
            count++
        }
        return bytes to count
    }

    // 1. Safe cleanable temp/staging/orphan/repair items (exact TemporaryFileCleanup preview)
    val cleanablePreview = if (cacheDir.isDirectory && !Files.isSymbolicLink(cacheDir.toPath())) {
        runCatching {
            TemporaryFileCleanup(
                cacheDirectory = cacheDir,
                now = { nowMs },
                noBackupDirectory = noBackupFilesDir,
            ).scan()
        }.getOrNull()
    } else null
    val cleanableCacheFileNames = cleanablePreview?.candidates
        ?.filter { it.kind == TemporaryFileKind.BACKUP_TRANSFER || it.kind == TemporaryFileKind.DUPLICATE_REPAIR }
        ?.map { it.stamp.name }?.toSet().orEmpty()
    val cleanableStagingDirNames = cleanablePreview?.candidates
        ?.filter { it.kind == TemporaryFileKind.STAGING_DIRECTORY }
        ?.map { it.stamp.name }?.toSet().orEmpty()
    val cleanableOrphanAutoNames = cleanablePreview?.candidates
        ?.filter { it.kind == TemporaryFileKind.ORPHAN_LOCAL_BACKUP }
        ?.map { it.stamp.name }?.toSet().orEmpty()

    val cacheCanonical = runCatching { cacheDir.canonicalFile }.getOrNull()
    val cleanableStagingPaths = if (cacheCanonical != null) {
        cleanableStagingDirNames.mapNotNull { runCatching { File(cacheCanonical, it).canonicalPath }.getOrNull() }.toSet()
    } else emptySet()

    var safeCleanableBytes = 0L
    var safeCleanableCount = 0
    var otherCacheBytes = 0L
    var otherCacheCount = 0
    walkFiles(cacheDir) { file ->
        val size = file.length().coerceAtLeast(0L)
        val fileCanonicalPath = runCatching { file.canonicalPath }.getOrNull()
        val isDirectSafeFile = cacheCanonical != null &&
            file.parentFile?.canonicalFile == cacheCanonical &&
            file.name in cleanableCacheFileNames
        val isInsideSafeStagingDir = fileCanonicalPath != null &&
            cleanableStagingPaths.any { stagingPath -> fileCanonicalPath.startsWith("$stagingPath${File.separator}") }
        if (isDirectSafeFile || isInsideSafeStagingDir) {
            safeCleanableBytes += size
            safeCleanableCount++
        } else {
            otherCacheBytes += size
            otherCacheCount++
        }
    }

    // 1b. Local auto-backup directory (no_backup/automatic-versions): separate orphaned payloads into safeCleanable
    // and valid completed checkpoints into local_auto_backups (zero double counting).
    val autoVersionsDir = noBackupFilesDir?.let { File(it, TemporaryFileCleanup.AUTOMATIC_VERSIONS_DIR) }
        ?.takeIf { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
    val autoVersionsCanonical = autoVersionsDir?.let { runCatching { it.canonicalFile }.getOrNull() }
    var localAutoBackupBytes = 0L
    var localAutoBackupCount = 0
    if (autoVersionsDir != null) {
        walkFiles(autoVersionsDir) { file ->
            val size = file.length().coerceAtLeast(0L)
            val isSafeOrphan = autoVersionsCanonical != null &&
                file.parentFile?.canonicalFile == autoVersionsCanonical &&
                file.name in cleanableOrphanAutoNames
            if (isSafeOrphan) {
                safeCleanableBytes += size
                safeCleanableCount++
            } else {
                localAutoBackupBytes += size
                localAutoBackupCount++
            }
        }
    }

    // 2. Chat attachments & images (filesDir/upload + filesDir/images); audio uploads route into voice_audio once.
    val uploadDir = File(filesDir, FileFolders.UPLOAD)
    val imagesDir = File(filesDir, "images")
    val uploadCanonical = runCatching { uploadDir.canonicalFile }.getOrNull()
    val topHeap = PriorityQueue<LargestAttachmentEntry>(compareBy<LargestAttachmentEntry> { it.sizeBytes }.thenBy { it.fileName })
    var uploadAttachmentBytes = 0L
    var uploadAttachmentCount = 0
    var voiceBytes = 0L
    var voiceCount = 0
    walkFiles(uploadDir) { file ->
        val size = file.length().coerceAtLeast(0L)
        val rel = if (uploadCanonical != null && file.parentFile?.canonicalFile == uploadCanonical) {
            "${FileFolders.UPLOAD}/${file.name}"
        } else {
            runCatching {
                val base = uploadCanonical?.toPath() ?: return@runCatching "${FileFolders.UPLOAD}/${file.name}"
                "${FileFolders.UPLOAD}/${base.relativize(file.toPath()).toString().replace(File.separatorChar, '/')}"
            }.getOrDefault("${FileFolders.UPLOAD}/${file.name}")
        }
        val isAudioUpload = rel in audioUploadRelativePaths || file.isLikelyAudioFile()
        if (isAudioUpload) {
            voiceBytes += size
            voiceCount++
        } else {
            uploadAttachmentBytes += size
            uploadAttachmentCount++
            if (topUploadLimit > 0) {
                val entry = LargestAttachmentEntry(
                    relativePath = rel,
                    fileName = file.name,
                    sizeBytes = size,
                    locked = rel in lockedRelativePaths,
                )
                if (topHeap.size < topUploadLimit) {
                    topHeap.offer(entry)
                } else if (size > topHeap.peek().sizeBytes) {
                    topHeap.poll()
                    topHeap.offer(entry)
                }
            }
        }
    }
    val largestUploads = topHeap.sortedByDescending { it.sizeBytes }
    val (imagesBytes, imagesCount) = walkStats(imagesDir)

    // 3. Dedicated voice/audio directories: count audio payloads under voice_audio and non-audio JSON configs under core!
    var voiceConfigBytes = 0L
    var voiceConfigCount = 0
    val voiceDirNames = setOf("voice", "voice_notes", "orbis-voice", "orbis-voice-notes", "orbis-call-audio", "audio")
    listOfNotNull(filesDir, noBackupFilesDir).forEach { root ->
        if (root.isDirectory && !Files.isSymbolicLink(root.toPath())) {
            root.listFiles().orEmpty()
                .filter { it.name.lowercase() in voiceDirNames || it.name.lowercase().startsWith("orbis-voice") }
                .forEach { dir ->
                    walkFiles(dir) { file ->
                        val size = file.length().coerceAtLeast(0L)
                        if (file.isLikelyAudioFile()) {
                            voiceBytes += size
                            voiceCount++
                        } else {
                            voiceConfigBytes += size
                            voiceConfigCount++
                        }
                    }
                }
        }
    }

    // 4. Stickers, characters, themes, fonts, skills, workshops (core creative assets, read-only display)
    var assetBytes = 0L
    var assetCount = 0
    val assetPrefixes = listOf(
        "orbis-sticker", "orbis-character", "orbis-theme", "orbis-pet",
        "orbis-garden", "orbis-gallery", "orbis-music", "orbis-workshop",
        "orbis-image-workshop", "orbis-companion-spaces", "orbis-creations",
        "orbis-spaces", FileFolders.FONTS, FileFolders.SKILLS, FileFolders.TOOL_OUTPUTS,
    )
    listOfNotNull(filesDir, noBackupFilesDir).forEach { root ->
        if (root.isDirectory && !Files.isSymbolicLink(root.toPath())) {
            root.listFiles().orEmpty()
                .filter { entry ->
                    val lower = entry.name.lowercase()
                    assetPrefixes.any { prefix -> lower.startsWith(prefix) }
                }
                .forEach { entry ->
                    val (b, c) = walkStats(entry)
                    assetBytes += b; assetCount += c
                }
        }
    }

    // 5. Chat database, datastore & remaining core app data (exclude files/workspaces so Linux rootfs doesn't starve core)
    val workspacesDir = File(filesDir, "workspaces").takeIf { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
    val excludedWorkspacePaths = workspacesDir?.let { runCatching { setOf(it.canonicalPath) }.getOrNull() }.orEmpty()

    val (dbBytes, dbCount) = walkStats(databasesDir)
    val (remainingFilesBytes, remainingFilesCount) = walkStats(filesDir, excludedWorkspacePaths)
    val (remainingNoBackupBytes, remainingNoBackupCount) = walkStats(noBackupFilesDir)
    val coreBytes = dbBytes + remainingFilesBytes + remainingNoBackupBytes + voiceConfigBytes
    val coreCount = dbCount + remainingFilesCount + remainingNoBackupCount + voiceConfigCount

    // 6. AI workspaces (walked last under its own generous visit cap so core stats are never starved)
    var workspaceBytes = 0L
    var workspaceCount = 0
    if (workspacesDir != null) {
        val wsCanonical = runCatching { workspacesDir.canonicalFile }.getOrNull()
        if (wsCanonical != null && seenRoots.add(wsCanonical.path)) {
            val wsStack = ArrayDeque<File>()
            wsStack.add(wsCanonical)
            var wsVisited = 0
            val wsLimit = maxVisitedEntries * 4
            while (wsStack.isNotEmpty()) {
                val current = wsStack.removeLast()
                if (Files.isSymbolicLink(current.toPath())) continue
                if (++wsVisited > wsLimit) {
                    truncated = true
                    break
                }
                if (current.isFile) {
                    workspaceBytes += current.length().coerceAtLeast(0L)
                    workspaceCount++
                } else if (current.isDirectory) {
                    current.listFiles()?.forEach(wsStack::add)
                }
            }
        }
    }

    val categories = buildList {
        add(
            StorageCategoryUsage(
                id = "safe_cache",
                title = "可安全一键清理",
                description = "超过 24 小时的备份/导入临时文件、中断打包目录、未完成孤立存档与重复修复副本，不影响聊天、记忆与正式存档",
                tier = StorageSafetyTier.SAFE_CACHE,
                bytes = safeCleanableBytes,
                fileCount = safeCleanableCount,
            )
        )
        if (otherCacheBytes > 0L || otherCacheCount > 0) {
            add(
                StorageCategoryUsage(
                    id = "runtime_cache",
                    title = "其他运行缓存",
                    description = "图片解码、24 小时内近期备份或网络缓存（暂不在安全自清理范围内，系统会按需回收）",
                    tier = StorageSafetyTier.MANAGED_MEDIA,
                    bytes = otherCacheBytes,
                    fileCount = otherCacheCount,
                )
            )
        }
        add(
            StorageCategoryUsage(
                id = "chat_attachments",
                title = "聊天附件与图片",
                description = "下方列表可单独或按时间清理；已锁定（头像/壁纸/保护图）自动跳过",
                tier = StorageSafetyTier.MANAGED_MEDIA,
                bytes = uploadAttachmentBytes + imagesBytes,
                fileCount = uploadAttachmentCount + imagesCount,
            )
        )
        add(
            StorageCategoryUsage(
                id = "voice_audio",
                title = "语音条与通话音频",
                description = "本机语音消息与短时通话音频，原声缓存到期自动清理",
                tier = StorageSafetyTier.MANAGED_MEDIA,
                bytes = voiceBytes,
                fileCount = voiceCount,
            )
        )
        if (localAutoBackupBytes > 0L || localAutoBackupCount > 0) {
            add(
                StorageCategoryUsage(
                    id = "local_auto_backups",
                    title = "本机正式自动存档",
                    description = "完整可恢复的本机应急存档（中断残留已归入上方可安全清理），仅展示占用",
                    tier = StorageSafetyTier.CORE_PROTECTED,
                    bytes = localAutoBackupBytes,
                    fileCount = localAutoBackupCount,
                )
            )
        }
        if (workspaceBytes > 0L || workspaceCount > 0) {
            add(
                StorageCategoryUsage(
                    id = "ai_workspaces",
                    title = "AI 工作区与运行环境",
                    description = "助手工作区文件与 Linux 环境，仅展示占用，不在此批量删除",
                    tier = StorageSafetyTier.CORE_PROTECTED,
                    bytes = workspaceBytes,
                    fileCount = workspaceCount,
                )
            )
        }
        add(
            StorageCategoryUsage(
                id = "creative_assets",
                title = "表情库、角色素材与主题包",
                description = "本机自建/导入素材、音乐与字体技能，仅展示占用，不在此页批量删除",
                tier = StorageSafetyTier.CORE_PROTECTED,
                bytes = assetBytes,
                fileCount = assetCount,
            )
        )
        add(
            StorageCategoryUsage(
                id = "chat_db_core",
                title = "聊天记录、记忆与配置",
                description = "核心对话数据库、星图/身体层与设置，严禁误删",
                tier = StorageSafetyTier.CORE_PROTECTED,
                bytes = coreBytes,
                fileCount = coreCount,
            )
        )
    }

    return OrbisStorageBreakdown(
        categories = categories,
        totalBytes = categories.sumOf { it.bytes },
        largestUploads = largestUploads,
        truncated = truncated,
    )
}
