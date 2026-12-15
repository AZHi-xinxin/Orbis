package me.rerere.rikkahub.data.orbis.workspace

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class WorkspaceServicePreset(
    val id: String,
    val name: String,
    val command: String,
    val cwd: String = "/workspace",
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
private data class WorkspaceServicePresetSnapshot(
    val version: Int = 1,
    val presets: List<WorkspaceServicePreset> = emptyList(),
)

/**
 * Local-only per-workspace saved background service presets (name + shell command + cwd)
 * so humans can start/stop frequently used local servers with one tap from the chat composer
 * or Workspace Detail page without retyping commands.
 */
class WorkspaceServicePresetStore internal constructor(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = locks.computeIfAbsent(directory.absoluteFile.path) { Any() }
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun rootFile(root: String): File {
        require(root.matches(ROOT_PATTERN)) { "workspace_preset_root_invalid" }
        val base = directory.canonicalFile
        val target = File(base, "$root.json")
        require(target.parentFile == base && target.name == "$root.json") { "workspace_preset_root_invalid" }
        return target
    }

    fun list(root: String): List<WorkspaceServicePreset> = synchronized(lock) {
        readSnapshot(root).presets
    }

    fun save(
        root: String,
        name: String,
        command: String,
        cwd: String = "/workspace",
        id: String? = null,
    ): WorkspaceServicePreset = synchronized(lock) {
        val cleanName = name.trim()
        val cleanCommand = command.trim()
        val cleanCwd = cwd.trim().ifBlank { "/workspace" }
        require(cleanName.isNotEmpty() && cleanName.length <= MAX_NAME_CHARS && cleanName.none(Char::isISOControl)) {
            "workspace_preset_name_invalid"
        }
        require(cleanCommand.isNotEmpty() && cleanCommand.toByteArray(Charsets.UTF_8).size <= MAX_COMMAND_BYTES && '\u0000' !in cleanCommand) {
            "workspace_preset_command_invalid"
        }
        require(cleanCwd.startsWith("/") && cleanCwd.length <= MAX_CWD_CHARS && '\u0000' !in cleanCwd && cleanCwd.none { it == '\n' || it == '\r' }) {
            "workspace_preset_cwd_invalid"
        }
        val current = readSnapshot(root).presets
        val existing = id?.let { targetId -> current.firstOrNull { it.id == targetId } }
        if (existing == null) {
            require(current.size < MAX_PRESETS_PER_WORKSPACE) { "workspace_preset_limit" }
        }
        val item = WorkspaceServicePreset(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = cleanName,
            command = cleanCommand,
            cwd = cleanCwd,
            createdAt = existing?.createdAt ?: now(),
        )
        val next = if (existing != null) {
            current.map { if (it.id == item.id) item else it }
        } else {
            current + item
        }
        writeSnapshot(root, WorkspaceServicePresetSnapshot(version = 1, presets = next))
        item
    }

    fun delete(root: String, id: String): Boolean = synchronized(lock) {
        val current = readSnapshot(root).presets
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return@synchronized false
        writeSnapshot(root, WorkspaceServicePresetSnapshot(version = 1, presets = next))
        true
    }

    private fun readSnapshot(root: String): WorkspaceServicePresetSnapshot {
        val target = rootFile(root)
        if (!target.exists()) return WorkspaceServicePresetSnapshot()
        require(target.isFile && target.length() in 1..MAX_FILE_BYTES) { "workspace_preset_corrupt" }
        val decoded = json.decodeFromString<WorkspaceServicePresetSnapshot>(target.readText(Charsets.UTF_8))
        require(decoded.version == 1 && decoded.presets.size <= MAX_PRESETS_PER_WORKSPACE) { "workspace_preset_corrupt" }
        return decoded
    }

    private fun writeSnapshot(root: String, snapshot: WorkspaceServicePresetSnapshot) {
        val target = rootFile(root)
        require(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "workspace_preset_storage_unavailable" }
        val bytes = json.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FILE_BYTES) { "workspace_preset_storage_full" }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            revision.value = revision.value + 1
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private val ROOT_PATTERN = Regex("[a-zA-Z0-9_-]{1,100}")
        private val locks = ConcurrentHashMap<String, Any>()
        const val MAX_PRESETS_PER_WORKSPACE = 20
        const val MAX_NAME_CHARS = 60
        const val MAX_COMMAND_BYTES = 4096
        const val MAX_CWD_CHARS = 512
        const val MAX_FILE_BYTES = 256 * 1024L

        @Volatile
        private var instance: WorkspaceServicePresetStore? = null

        fun get(context: Context): WorkspaceServicePresetStore = instance ?: synchronized(this) {
            instance ?: WorkspaceServicePresetStore(
                File(context.applicationContext.noBackupFilesDir, "workspace-sessions/presets")
            ).also { instance = it }
        }
    }
}
