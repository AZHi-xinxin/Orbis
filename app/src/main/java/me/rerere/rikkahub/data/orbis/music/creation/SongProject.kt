package me.rerere.rikkahub.data.orbis.music.creation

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

internal val songJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
internal const val SONG_MAX_FILE_BYTES = 512L * 1024 * 1024
@Serializable internal enum class SongFileRole(val title: String) {
    ORIGINAL("原曲"), VOCALS("原人声"), BACKING("伴奏"), CONVERTED("新人声"), FINAL("合成成品")
}
@Serializable internal data class SongFile(
    val id: String = UUID.randomUUID().toString(), val role: SongFileRole,
    val name: String, val relativePath: String, val sha256: String, val bytes: Long,
    val durationMs: Long, val createdAt: Long = System.currentTimeMillis(), val trackId: String? = null, val sourceJobId: String? = null,
)
@Serializable internal data class SongPluginBinding(val provider: String, val owner: String, val id: String, val hash: String)
@Serializable internal data class SongJob(
    val id: String = UUID.randomUUID().toString(), val provider: String, val action: String,
    val state: String = "submitting", val externalId: String? = null,
    val createdAt: Long = System.currentTimeMillis(), val updatedAt: Long = createdAt,
    val detail: String = "", val result: String = "", val urls: List<String> = emptyList(),
    val serverId: String? = null, val toolName: String? = null, val plugin: SongPluginBinding? = null, val savedDownloads: Set<String> = emptySet(),
)
@Serializable internal data class SongProject(
    val id: String = UUID.randomUUID().toString(), val owner: String, val author: String,
    val title: String, val lyrics: String = "", val style: String = "", val instrumental: Boolean = false,
    val revision: Long = 1, val createdAt: Long = System.currentTimeMillis(), val updatedAt: Long = createdAt,
    val files: List<SongFile> = emptyList(), val jobs: List<SongJob> = emptyList(), val operationId: String? = null,
)
@Serializable internal data class SongCreationState(
    val schema: Int = 1, val projects: List<SongProject> = emptyList(),
    val draftEnabledOwners: Set<String> = emptySet(),
)

/** App singleton owns all writes; stored separately from music library so failed work never removes songs. */
internal class SongProjectStore(val root: File) {
    private val file = File(root, "projects.json")
    private val loaded = runCatching { if(file.exists()) {
        check(file.length() <= 24L * 1024 * 1024) { "歌曲项目记录过大" }
        songJson.decodeFromString<SongCreationState>(file.readText()).also(::validate)
    } else SongCreationState() }
    val loadError = loaded.exceptionOrNull()?.let { "歌曲项目暂时无法读取，原文件已保留" }
    private val mutable = MutableStateFlow(loaded.getOrDefault(SongCreationState()))
    val state = mutable.asStateFlow()
    private fun validate(s: SongCreationState) {
        require(s.schema == 1 && s.projects.size <= 500)
        require(s.projects.map { it.id }.distinct().size == s.projects.size)
        s.projects.forEach { p ->
            require(p.id.validSongId() && p.revision > 0 && p.files.size <= 100 && p.jobs.size <= 200)
            validateDraft(p.title, p.lyrics, p.style)
            p.files.forEach { f ->
                require(f.id.validSongId() && f.relativePath.matches(Regex("[a-f0-9-]{36}/[a-f0-9-]{36}\\.[a-z0-9]{1,8}")))
                require(f.relativePath.startsWith(p.id + "/") && f.sha256.matches(Regex("[a-f0-9]{64}")))
                require(f.bytes in 1..SONG_MAX_FILE_BYTES && f.durationMs > 0)
            }
            require(p.jobs.all { it.id.validSongId() && it.state in JOB_STATES && it.result.length <= 200_000 && it.urls.size <= 100 })
        }
    }
    @Synchronized private fun update(fn: (SongCreationState) -> SongCreationState) {
        check(loadError == null) { loadError ?: "歌曲项目无法读取" }
        val next = fn(mutable.value); validate(next)
        val bytes = songJson.encodeToString(next).toByteArray()
        check(bytes.size <= 24 * 1024 * 1024) { "歌曲项目记录已满" }
        check(root.isDirectory || root.mkdirs()) { "无法创建歌曲项目目录" }
        val temp = File(root, "projects-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            mutable.value = next
        } finally { temp.delete() }
    }
    fun get(id: String) = state.value.projects.firstOrNull { it.id == id } ?: error("歌曲项目不存在")
    fun draftEnabled(owner: String) = owner in state.value.draftEnabledOwners && loadError == null
    fun enableDraft(owner: String, enabled: Boolean) = update { it.copy(draftEnabledOwners = if(enabled) it.draftEnabledOwners + owner else it.draftEnabledOwners - owner) }
    @Synchronized fun create(owner: String, author: String, title: String, lyrics: String = "", style: String = "", instrumental: Boolean = false, operationId: String? = null): SongProject {
        validateDraft(title, lyrics, style)
        if(operationId != null) {
            require(operationId.validSongId()) { "operation_id需要固定UUID，重试保持原值" }
            state.value.projects.firstOrNull { it.owner == owner && it.operationId == operationId }?.let { old ->
                check(old.title == title.trim() && old.lyrics == lyrics && old.style == style && old.instrumental == instrumental) { "同一operation_id已对应不同草稿，请先读取已有项目" }
                return old
            }
        }
        val p = SongProject(owner = owner, author = author.take(200), title = title.trim(), lyrics = lyrics, style = style, instrumental = instrumental, operationId = operationId)
        update { check(it.projects.size < 500) { "最多保存500个歌曲项目" }; it.copy(projects = listOf(p) + it.projects) }
        return p
    }
    fun edit(id: String, expected: Long, title: String, lyrics: String, style: String, instrumental: Boolean, owner: String? = null): SongProject {
        validateDraft(title, lyrics, style)
        return change(id) { p ->
            check(p.revision == expected) { "草稿已被修改，请重新打开后保存" }
            check(owner == null || p.owner == owner) { "只能修改自己的歌曲草稿" }
            p.copy(title = title.trim(), lyrics = lyrics, style = style, instrumental = instrumental)
        }
    }
    @Synchronized fun change(id: String, fn: (SongProject) -> SongProject): SongProject {
        var result: SongProject? = null
        update { s ->
            val old = s.projects.firstOrNull { it.id == id } ?: error("歌曲项目不存在")
            val next = fn(old).copy(revision = old.revision + 1, updatedAt = System.currentTimeMillis())
            check(next.id == old.id && next.owner == old.owner)
            result = next; s.copy(projects = s.projects.map { if(it.id == id) next else it })
        }
        return result!!
    }
    fun addFile(id: String, f: SongFile) = change(id) { p ->
        check(p.files.size < 100) { "这个项目已有100份音轨" }; p.copy(files = p.files + f)
    }
    fun begin(id: String, job: SongJob): SongJob {
        change(id) { p ->
            check(p.jobs.none { it.state == "submitting" || (it.provider == job.provider && it.action == job.action && it.state in setOf("running", "unknown")) }) {
                "已有进行中或结果未知的同类任务，请先查询原任务或到官网核对"
            }
            check(p.jobs.size < 200) { "这个项目的任务记录已满" }
            p.copy(jobs = p.jobs + job)
        }; return job
    }
    fun updateJob(id: String, jobId: String, fn: (SongJob) -> SongJob) = change(id) { p ->
        check(p.jobs.any { it.id == jobId })
        p.copy(jobs = p.jobs.map { if(it.id == jobId) fn(it).copy(updatedAt = System.currentTimeMillis()) else it })
    }
    /** Called once by runtime creation. An interrupted submission is never submitted again. */
    fun recoverInterrupted() {
        if(loadError != null || state.value.projects.none { p -> p.jobs.any { it.state == "submitting" } }) return
        update { s -> s.copy(projects = s.projects.map { p -> p.copy(jobs = p.jobs.map { j ->
            if(j.state == "submitting") j.copy(state = if(j.provider == "local") "error" else "unknown",
                detail = if(j.provider == "local") "本机处理已中断，可以重新合成；原音轨保持" else "上次提交未取得完整回执，请先到服务商作品/任务记录核对，避免重复生成") else j
        }) }) }
    }
    fun audio(f: SongFile): File {
        val target = File(root, f.relativePath).canonicalFile
        check(target.toPath().startsWith(root.canonicalFile.toPath()) && target.isFile) { "音轨文件不存在，请重新导入" }
        return target
    }
    companion object {
        val JOB_STATES = setOf("submitting", "running", "success", "error", "cancelled", "unknown", "received")
        fun validateDraft(title: String, lyrics: String, style: String) {
            require(title.trim().isNotBlank() && title.length <= 200) { "歌名需要1至200字" }
            require(lyrics.length <= 40_000 && style.length <= 8_000) { "歌词或风格提示过长" }
        }
    }
}
internal fun String.validSongId() = matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
internal fun SongProject.draftText() = buildString {
    append("歌名：").append(title).append("\n风格：").append(style)
    append("\n纯伴奏：").append(if(instrumental) "是" else "否").append("\n\n歌词：\n").append(lyrics)
}
