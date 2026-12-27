package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.orbis.theme.ThemeBackup
import me.rerere.rikkahub.data.orbis.plugins.PluginBackup
import java.io.ByteArrayOutputStream
import java.io.File
import me.rerere.rikkahub.data.files.FileProtection
import me.rerere.rikkahub.data.orbis.voice.VoiceCallBackup
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import me.rerere.rikkahub.data.orbis.gallery.GalleryBackup
import me.rerere.rikkahub.data.orbis.activities.ActivitiesBackup
import me.rerere.rikkahub.data.orbis.spaces.CompanionSpacesBackup
import me.rerere.rikkahub.data.ai.contextpruning.ContextPruningBackup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.orbis.OrbisKaomojiRepository
import me.rerere.rikkahub.data.orbis.OrbisKaomojiState
import me.rerere.rikkahub.data.orbis.schedule.ORBIS_SCHEDULE_MAX_BYTES
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleSnapshot
import me.rerere.rikkahub.data.orbis.schedule.validOrbisScheduleText
import me.rerere.rikkahub.data.orbis.schedule.validateOrbisScheduleSnapshot

/** Exact, credential-free addition to FILES; never walk or copy a whole application directory. */
internal object OrbisLocalToolBackup {
    const val SCHEDULE = "orbis-schedule/schedule-v1.json"
    const val KAOMOJI = "orbis-kaomoji/library-v1.json"
    val paths: List<String> = listOf(SCHEDULE, KAOMOJI, FileProtection.PATH)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }

    fun maxBytes(path: String): Int? = when (path) {
        SCHEDULE -> ORBIS_SCHEDULE_MAX_BYTES
        KAOMOJI -> OrbisKaomojiRepository.MAX_STORAGE_CHARS * 4
        FileProtection.PATH -> FileProtection.MAX_BYTES
        else -> VoiceCallBackup.maxBytes(path) ?: GalleryBackup.maxBytes(path) ?: ContextPruningBackup.maxBytes(path) ?: CompanionSpacesBackup.maxBytes(path) ?: ActivitiesBackup.maxBytes(path) ?: ThemeBackup.maxBytes(path) ?: PluginBackup.maxBytes(path)
    }

    fun encodeSchedule(value: OrbisScheduleSnapshot): ByteArray = json.encodeToString(value).toByteArray(Charsets.UTF_8).also { validate(SCHEDULE, it) }
    fun encodeKaomoji(value: OrbisKaomojiState): ByteArray = json.encodeToString(value).toByteArray(Charsets.UTF_8).also { validate(KAOMOJI, it) }

    fun validate(path: String, bytes: ByteArray) {
        when (path) {
            SCHEDULE -> schedule(bytes)
            KAOMOJI -> kaomoji(bytes)
            FileProtection.PATH -> FileProtection.decode(text(path, bytes, setOf("version", "automatic", "overrides")))
            else -> if (ContextPruningBackup.maxBytes(path) != null) ContextPruningBackup.validate(path, bytes)
                else if (ThemeBackup.maxBytes(path) != null) ThemeBackup.validate(path, bytes)
                else if (PluginBackup.maxBytes(path) != null) PluginBackup.validate(path, bytes)
                else if (ActivitiesBackup.maxBytes(path) != null) ActivitiesBackup.validate(path, bytes)
                else error("local_tool_backup_unknown_path")
        }
    }

    private fun text(path: String, bytes: ByteArray, keys: Set<String>): String {
        require(bytes.size in 1..requireNotNull(maxBytes(path))) { invalid(path) }
        val text = try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }
            catch (_: Exception) { error(invalid(path)) }
        val document = try { json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null }
        require(document != null && document.keys == keys) { invalid(path) }
        return text
    }

    private fun schedule(bytes: ByteArray): OrbisScheduleSnapshot = try {
        json.decodeFromString<OrbisScheduleSnapshot>(text(SCHEDULE, bytes, setOf("version", "revision", "entries")))
            .also(::validateOrbisScheduleSnapshot)
    } catch (_: Exception) { error(invalid(SCHEDULE)) }

    private fun kaomoji(bytes: ByteArray): OrbisKaomojiState = try {
        val source = text(KAOMOJI, bytes, setOf("version", "entries"))
        require(source.length <= OrbisKaomojiRepository.MAX_STORAGE_CHARS)
        json.decodeFromString<OrbisKaomojiState>(source).also { value ->
            require(value.version == 1 && value.entries.size <= OrbisKaomojiRepository.MAX_ENTRIES)
            require(value.entries.map { it.id }.distinct().size == value.entries.size)
            require(value.entries.map { it.text }.distinct().size == value.entries.size)
            value.entries.forEach {
                require(OrbisKaomojiRepository.normalize(it) == it)
            }
        }
    } catch (_: Exception) { error(invalid(KAOMOJI)) }

    /** Preserve local-only records; identical IDs skip, differing contents reject the entire restore. */
    fun merge(path: String, current: ByteArray?, incoming: ByteArray): ByteArray {
        validate(path, incoming)
        if (current == null) return incoming.copyOf()
        validate(path, current)
        return when (path) {
            SCHEDULE -> {
                val before = schedule(current)
                val backup = schedule(incoming)
                val indexed = before.entries.associateBy { it.id }
                require(backup.entries.all { indexed[it.id] == null || indexed[it.id] == it }) { conflict(path) }
                val additions = backup.entries.filter { it.id !in indexed }
                if (additions.isEmpty()) current.copyOf() else {
                    val revision = maxOf(before.revision, backup.revision)
                    require(revision < Int.MAX_VALUE) { conflict(path) }
                    encodeSchedule(before.copy(revision = revision + 1, entries = before.entries + additions))
                }
            }
            KAOMOJI -> {
                val before = kaomoji(current)
                val backup = kaomoji(incoming)
                val ids = before.entries.associateBy { it.id }
                val texts = before.entries.associateBy { it.text }
                require(backup.entries.all { (ids[it.id] == null || ids[it.id] == it) &&
                    (texts[it.text] == null || texts[it.text] == it) }) { conflict(path) }
                val additions = backup.entries.filter { it.id !in ids }
                if (additions.isEmpty()) current.copyOf() else encodeKaomoji(before.copy(entries = before.entries + additions))
            }
            FileProtection.PATH -> {
                val before = FileProtection.decode(current.toString(Charsets.UTF_8))
                val backup = FileProtection.decode(incoming.toString(Charsets.UTF_8))
                // A restore must never silently unlock a locally protected file.
                val keys = before.overrides.keys + backup.overrides.keys
                val merged = before.copy(automatic = before.automatic + backup.automatic,
                    overrides = keys.associateWith { before.isLocked(it) || backup.isLocked(it) })
                FileProtection.encode(merged).toByteArray()
            }
            else -> error("local_tool_backup_unknown_path")
        }
    }

    /** Used on private staging before publication. Bad local-tool data cannot stage a partial restore. */
    fun validateStaged(payload: File) {
        VoiceCallBackup.validateStaged(payload)
        ActivitiesBackup.validateStaged(payload)
        ThemeBackup.validateStaged(payload)
        PluginBackup.validateStaged(payload)
        GalleryBackup.validateStaged(payload)
        CompanionSpacesBackup.validateStaged(payload)
        ContextPruningBackup.validateStaged(payload)
        paths.forEach { path ->
            val source = exactFile(File(payload, "files"), path)
            if (source.exists()) validate(path, readBounded(path, source))
        }
    }

    /** Startup only, before any repository opens; prepare all merges before changing any payload file. */
    fun prepareBeforeJournal(payload: File, liveFiles: File) {
        VoiceCallBackup.prepareBeforeJournal(payload, liveFiles)
        ActivitiesBackup.prepareBeforeJournal(payload, liveFiles)
        ThemeBackup.prepareBeforeJournal(payload, liveFiles)
        PluginBackup.prepareBeforeJournal(payload, liveFiles)
        GalleryBackup.prepareBeforeJournal(payload, liveFiles)
        CompanionSpacesBackup.prepareBeforeJournal(payload, liveFiles)
        ContextPruningBackup.prepareBeforeJournal(payload, liveFiles)
        preparePaths(payload, liveFiles, paths)
    }

    /** An explicit historical restore may replace progress, but must not unlock protected files. */
    fun prepareReplacementBeforeJournal(payload: File, liveFiles: File) {
        validateStaged(payload)
        ThemeBackup.stripRestoredPermissions(payload)
        PluginBackup.stripRestoredPermissions(payload)
        CompanionSpacesBackup.stripRestoredPermissions(payload, liveFiles)
        preparePaths(payload, liveFiles, listOf(FileProtection.PATH))
    }

    private fun preparePaths(payload: File, liveFiles: File, selectedPaths: List<String>) {
        val prepared = selectedPaths.mapNotNull { path ->
            val source = exactFile(File(payload, "files"), path)
            if (!source.exists()) null else {
                val target = exactFile(liveFiles, path)
                val backup = exactFile(liveFiles, "$path.bak")
                val unfinished = exactFile(liveFiles, "$path.new")
                // Match AtomicFile's committed choice without openRead (which could mutate live files).
                val committed = when { backup.exists() -> backup; target.exists() -> target; else -> null }
                require(committed != null || !unfinished.exists()) { invalid(path) }
                source to merge(path, committed?.let { readBounded(path, it) }, readBounded(path, source))
            }
        }
        prepared.forEach { (file, bytes) -> PendingRestore.writeDurably(file, bytes.toString(Charsets.UTF_8)) }
    }

    /** Sidecars are journalled with originals, not blindly deleted or restored from an archive. */
    fun sidecarPaths(installedPaths: Set<String>): List<String> = paths.filter { "files/$it" in installedPaths }
        .flatMap { listOf("files/$it.bak", "files/$it.new") } + GalleryBackup.sidecarPaths(installedPaths) +
        CompanionSpacesBackup.sidecarPaths(installedPaths) + ActivitiesBackup.sidecarPaths(installedPaths) + VoiceCallBackup.sidecarPaths(installedPaths)

    private fun exactFile(root: File, path: String): File {
        val canonicalRoot = root.canonicalFile
        val file = File(canonicalRoot, path)
        require(file.absoluteFile == file.canonicalFile && (!file.exists() || file.isFile)) { "local_tool_backup_unsafe_path" }
        require(file.canonicalPath.startsWith(canonicalRoot.path + File.separator)) { "local_tool_backup_unsafe_path" }
        return file
    }

    private fun readBounded(path: String, file: File): ByteArray {
        require(file.isFile && file.length() in 1..requireNotNull(maxBytes(path)).toLong()) { invalid(path) }
        return file.inputStream().use { input ->
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(result.size().toLong() + count <= requireNotNull(maxBytes(path))) { invalid(path) }
                result.write(buffer, 0, count)
            }
            result.toByteArray()
        }
    }

    private fun invalid(path: String) = when (path) {
        SCHEDULE -> "local_tool_backup_invalid_schedule"
        FileProtection.PATH -> "file_protection_invalid"
        else -> "local_tool_backup_invalid_kaomoji"
    }
    private fun conflict(path: String) = if (path == SCHEDULE) "local_tool_backup_conflict_schedule" else "local_tool_backup_conflict_kaomoji"

    fun publicError(code: String?): String? = when (code) {
        "theme_backup_conflict" -> "主题存在同编号不同版本，恢复已停止，原外观保留。"
        "theme_backup_invalid", "theme_backup_path", "theme_backup_asset_missing" -> "主题或图片未通过校验，恢复已停止，原外观保留。"
        "voice_backup_owner", "voice_backup_path", "voice_backup_invalid" -> "通话档案内容或助手归属校验失败，未改动本机记录。"
        "voice_backup_conflict" -> "通话档案与本机已有记录不同，未覆盖原记录；可在版本恢复中明确选择要恢复的历史版本。"
        "activity_backup_conflict" -> "宠物或学习机档案与本机已有进度不同，未覆盖本机档案。请保留两份备份，迁移到无冲突的安装中恢复。"
        "activity_backup_invalid", "activity_backup_path" -> "宠物或学习机备份内容未通过检查，未改动本机档案。"
        "character_backup_owner" -> "角色素材与备份中的助手身份不匹配，整次恢复已停止；不会把素材转给当前助手或按名称猜测归属。"
        "character_backup_path", "character_backup_invalid" -> "角色素材备份的路径、图片或完整性未通过校验，整次恢复已停止；本机角色和其他助手素材保留。"
        "file_protection_invalid", "file_protection_unsafe_path" -> "附件锁定清单校验失败，整次恢复已停止；本机文件与保护状态保留。"
        "space_backup_conflict" -> "共同空间、秘密基地或照片墙存在同编号但不同内容，整次恢复已停止；本机内容保留，请核对备份。"
        "space_backup_invalid", "space_backup_path", "space_backup_unreferenced" -> "空间或照片的备份内容、路径或完整性校验失败，整次恢复已停止；本机内容保留。"
        "context_pruning_backup_conflict" -> "上下文清理标记存在编号冲突或合并后超出安全上限，整次恢复已停止；本机原文和清理状态保留。"
        "context_pruning_backup_owner" -> "上下文清理标记与将恢复的助手或聊天窗口不匹配，整次恢复已停止；请同时选择对应的聊天数据库与文件。"
        "context_pruning_backup_invalid", "context_pruning_backup_path", "context_pruning_unreadable" -> "上下文清理标记的格式、大小或路径校验失败，整次恢复已停止；本机聊天原文未被删除。"
        "gallery_backup_conflict" -> "格子中存在同一编号但内容不同的作品或答案，整次恢复已停止；已有内容保留，请先核对来源。"
        "gallery_backup_invalid", "gallery_backup_path", "gallery_backup_unreferenced", "gallery_body_invalid" -> "格子备份内容或路径校验未通过，整次恢复已停止；请保留原文件并核对。"
        "local_tool_backup_invalid_schedule" -> "课表与日程备份格式、大小或本机原文件有问题；未覆盖本机数据，请保留原备份并核对。"
        "local_tool_backup_invalid_kaomoji" -> "颜文字备份格式、大小或本机原文件有问题；未覆盖本机数据，请保留原备份并核对。"
        "local_tool_backup_conflict_schedule" -> "课表与日程存在同一编号但内容不同的记录，整次恢复已停止并保留原数据；请先在原设备核对并重新备份。"
        "local_tool_backup_conflict_kaomoji" -> "颜文字存在编号或文字冲突，整次恢复已停止并保留原数据；请先在原设备核对并重新备份。"
        "local_tool_backup_unsafe_path" -> "本地工具资料路径异常，整次恢复已停止并保留原数据。"
        else -> null
    }
}
