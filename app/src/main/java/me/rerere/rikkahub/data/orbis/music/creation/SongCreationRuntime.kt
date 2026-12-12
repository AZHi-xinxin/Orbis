package me.rerere.rikkahub.data.orbis.music.creation

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.music.MusicImportFile
import me.rerere.rikkahub.data.orbis.music.MusicImporter
import me.rerere.rikkahub.data.orbis.music.MusicRuntime
import me.rerere.rikkahub.data.orbis.plugins.PluginSchema
import me.rerere.rikkahub.data.orbis.plugins.PluginSecrets
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

internal class SongCreationRuntime private constructor(private val context: Context) {
    val store = SongProjectStore(File(context.filesDir, "orbis-music/creation"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messages = MutableStateFlow<String?>(null)
    val message = messages.asStateFlow()
    private val downloader = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .connectTimeout(25, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).also { addresses ->
                require(addresses.isNotEmpty() && addresses.none { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress || it.isMulticastAddress ||
                    ((it.address.size == 4 && (it.address[0].toInt() and 0xff) == 100 && (it.address[1].toInt() and 0xc0) == 64) ||
                    (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc)) }) { "服务返回的下载地址不是公开音频地址" }
            }
        }).build()
    private val knownVoices = ConcurrentHashMap<String, Map<Long, KitsVoice>>()
    private val polling = ConcurrentHashMap<String, Job>()
    private val pollSlots = Semaphore(3)
    init {
        runCatching { store.recoverInterrupted() }.onFailure { messages.value = "歌曲任务接续未完成，原记录已保留，请查看处理记录" }
        store.state.value.projects.forEach { project ->
            project.jobs.filter { it.provider == "kits" && it.state == "running" && it.externalId != null && jobPluginLive(it) }.forEach { pollKits(project.id, it.id) }
        }
    }
    fun dismissMessage() { messages.value = null }
    fun hasKitsKey(owner: String): Boolean = runCatching {
        val binding = OfficialSongPlugins.require(context, owner, "kits")
        check(OfficialSongPlugins.host(context, binding).hasPermission(binding.id, binding.hash, "secrets"))
        !PluginSecrets(context, owner, binding.id).get("kits-key").isNullOrBlank()
    }.getOrDefault(false)
    suspend fun saveKitsKey(owner: String, value: String) {
        require(value.trim().length in 1..4096) { "请填写有效的Kits API Token" }
        OfficialSongPlugins.call(context, OfficialSongPlugins.require(context, owner, "kits"), "configure", buildJsonObject { put("token", value.trim()) })
        knownVoices.remove(owner)
    }
    suspend fun voices(owner: String, myModels: Boolean = true): List<KitsVoice> {
        val result = OfficialSongPlugins.call(context, OfficialSongPlugins.require(context, owner, "kits"), "voices", buildJsonObject { put("myModels", myModels) })
        return result["voices"]!!.jsonArray.map { KitsVoice(it.jsonObject["id"]!!.jsonPrimitive.long, it.jsonObject["title"]!!.jsonPrimitive.content, it.jsonObject["isUsable"]?.jsonPrimitive?.booleanOrNull == true) }.also { knownVoices[owner] = it.associateBy { voice -> voice.id } }
    }
    private fun jobPluginLive(job: SongJob) = job.plugin?.let { OfficialSongPlugins.live(context, it) } == true
    private fun jobPlugin(job: SongJob) = job.plugin?.takeIf { OfficialSongPlugins.live(context, it) } ?: error("本次任务的歌曲插件已关闭、卸载或更换版本，请先核对插件")
    private suspend fun queryPluginJob(job: SongJob): KitsJobResult {
        val binding = jobPlugin(job)
        val result = OfficialSongPlugins.call(context, binding, "query", buildJsonObject { put("action", job.action); put("id", job.externalId ?: error("缺少原任务ID")) })
        return parseKitsSongJob(job.action, result)
    }
    private fun report(e: Exception): String = when(e) {
        is SongProviderHttpError -> when(e.status) {
            401, 403 -> "Kits授权未通过，请检查连接与账户权限"
            429 -> "Kits请求过于频繁，请稍后查询；没有自动重复提交"
            else -> "服务返回 HTTP ${e.status}，原文件和任务记录已保留"
        }
        is java.io.IOException -> "连接中断，请查看任务记录；不会自动重复提交"
        else -> e.message?.take(160) ?: "操作未完成，原文件已保留"
    }
    fun local(block: suspend () -> Unit) { scope.launch { try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { messages.value = report(e) } } }
    suspend fun import(projectId: String, role: SongFileRole, uri: Uri) = withContext(Dispatchers.IO) {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if(it.moveToFirst()) it.getString(0) else null } ?: "音轨.audio"
        val temporary = scratch("import", ".part")
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> temporary.outputStream().use { out ->
                val buffer = ByteArray(65536); var count = 0L
                while(true) { currentCoroutineContext().ensureActive(); val n = input.read(buffer); if(n < 0) break
                    count += n; require(count <= SONG_MAX_FILE_BYTES) { "单条音轨不能超过512 MB" }; out.write(buffer, 0, n) }
            } } ?: error("无法读取所选音轨")
            keepFile(projectId, role, temporary, name)
        } finally { temporary.delete() }
    }
    private fun scratch(prefix: String, suffix: String): File = File.createTempFile("song-$prefix-", suffix,
        File(context.cacheDir, "song-creation").apply { mkdirs() })
    private fun keepFile(projectId: String, role: SongFileRole, source: File, name: String, sourceJobId: String? = null): SongFile {
        val p = store.get(projectId)
        require(source.length() in 1..SONG_MAX_FILE_BYTES) { "音轨为空或超过512 MB" }
        val retriever = MediaMetadataRetriever()
        val duration = try { retriever.setDataSource(source.path); retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0 }
        finally { retriever.release() }
        require(duration > 0) { "下载内容不是可播放音轨，请使用原始音频文件或下载链接" }
        val extension = name.substringBefore('?').substringAfterLast('.', "audio").lowercase().takeIf { it in AUDIO_EXTENSIONS } ?: "audio"
        val fileId = UUID.randomUUID().toString(); val relative = "${p.id}/$fileId.$extension"
        val destination = File(store.root, relative); destination.parentFile!!.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input -> val buffer = ByteArray(65536); while(true) { val n = input.read(buffer); if(n < 0) break; digest.update(buffer, 0, n) } }
        val f = SongFile(fileId, role, name.take(200), relative, digest.digest().joinToString("") { "%02x".format(it) }, source.length(), duration, sourceJobId = sourceJobId)
        synchronized(store) {
            if(sourceJobId != null) store.get(projectId).files.firstOrNull { it.sourceJobId == sourceJobId && it.role == role }?.let { return it }
            require(source.renameTo(destination)) { "无法保存音轨文件" }
            try {
                if(sourceJobId == null) store.addFile(projectId, f)
                else store.change(projectId) { p ->
                    check(p.jobs.any { it.id == sourceJobId })
                    check(p.files.size < 100) { "这个项目已有100份音轨" }
                    p.copy(files = p.files + f, jobs = p.jobs.map { if(it.id == sourceJobId) it.copy(savedDownloads = it.savedDownloads + role.name) else it })
                }
            } catch(e: Throwable) { destination.delete(); throw e }
            return f
        }
    }
    suspend fun download(projectId: String, role: SongFileRole, url: String, sourceJobId: String? = null, stillAllowed: () -> Unit = {}): SongFile = withContext(Dispatchers.IO) {
        var current = requireSongDownloadUrl(url); var hops = 0
        val temporary = scratch("download", ".part")
        try {
            while(true) {
                currentCoroutineContext().ensureActive()
                stillAllowed()
                downloader.newCall(Request.Builder().url(current).get().build()).execute().use { response ->
                    if(response.code in setOf(301, 302, 303, 307, 308)) {
                        check(++hops <= 5) { "音频下载重定向过多" }
                        val next = current.resolve(response.header("Location") ?: error("下载跳转缺少地址")) ?: error("下载地址无效")
                        current = requireSongDownloadUrl(next.toString())
                    } else {
                        require(response.isSuccessful) { "音频下载返回 HTTP ${response.code}" }
                        require(response.body.contentLength() <= SONG_MAX_FILE_BYTES) { "音轨超过512 MB" }
                        response.body.byteStream().use { input -> temporary.outputStream().use { out ->
                            val buffer = ByteArray(65536); var count = 0L
                            while(true) { currentCoroutineContext().ensureActive(); stillAllowed(); val n = input.read(buffer); if(n < 0) break
                                count += n; require(count <= SONG_MAX_FILE_BYTES) { "音轨超过512 MB" }; out.write(buffer, 0, n) }
                        } }
                        val ext = when(response.body.contentType()?.toString()?.substringBefore(';')) { "audio/mpeg" -> "mp3"; "audio/wav", "audio/x-wav" -> "wav"; "audio/flac" -> "flac"; "audio/mp4" -> "m4a"; else -> current.pathSegments.last().substringAfterLast('.', "audio") }
                        stillAllowed()
                        return@withContext keepFile(projectId, role, temporary, "${role.title}.$ext", sourceJobId)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") error("下载未完成")
        } finally { temporary.delete() }
    }
    suspend fun addToLibrary(projectId: String, fileId: String) = withContext(Dispatchers.IO) {
        val project = store.get(projectId); val file = project.files.first { it.id == fileId }
        val music = MusicRuntime.get(context)
        val result = MusicImporter(context, music.store).import(listOf(MusicImportFile(Uri.fromFile(store.audio(file)), file.name,
            title = project.title + if(file.role == SongFileRole.ORIGINAL || file.role == SongFileRole.FINAL) "" else " · ${file.role.title}", artist = project.author)), progress = { _, _ -> })
        check(result.failed.isEmpty() && result.ids.isNotEmpty()) { "加入曲库失败，项目音轨仍已保留" }
        val trackId = result.ids.first()
        music.store.lyrics(trackId, project.lyrics)
        store.change(projectId) { p -> p.copy(files = p.files.map { if(it.id == fileId) it.copy(trackId = trackId) else it }) }
        messages.value = "已加入星河音乐，可从歌曲列表播放"
        trackId
    }
    suspend fun play(projectId: String, fileId: String) {
        val existing = store.get(projectId).files.first { it.id == fileId }.trackId
        val music = MusicRuntime.get(context)
        val trackId = if(existing != null && music.store.state.value.tracks.any { it.id == existing }) existing else addToLibrary(projectId, fileId)
        music.command("play", ids = listOf(trackId), repeat = "off")
        messages.value = null
    }
    suspend fun export(file: SongFile, target: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.openOutputStream(target, "wt")?.use { out -> store.audio(file).inputStream().use { input ->
            val b = ByteArray(65536); while(true) { currentCoroutineContext().ensureActive(); val n = input.read(b); if(n < 0) break; out.write(b, 0, n) }
        } } ?: error("无法写入所选位置")
        messages.value = "音轨已导出"
    }
    suspend fun submitKits(projectId: String, action: String, sourceId: String, voiceId: Long? = null) = withContext(Dispatchers.IO) {
        val project = store.get(projectId)
        val binding = OfficialSongPlugins.require(context, project.owner, "kits")
        check(hasKitsKey(project.owner)) { "请先在Kits插件连接中填写Token" }
        val source = project.files.firstOrNull { it.id == sourceId } ?: error("请选择音轨")
        val file = store.audio(source)
        validateKitsSongSubmission(action, file, voiceId)
        if(action == "convert") check(voiceId?.let { knownVoices[project.owner]?.get(it)?.isUsable } == true) { "请先重新读取音色，选择已准备好的声音" }
        val privateFiles = OfficialSongPlugins.scopedFiles(context, binding)
        val name = "song-upload-${UUID.randomUUID()}.${file.extension}"
        file.inputStream().use { privateFiles.writeStream(name, it) { check(OfficialSongPlugins.live(context, binding)) { "歌曲插件已关闭" } } }
        val job = try { store.begin(projectId, SongJob(provider = "kits", action = action, plugin = binding)) }
            catch(e: Throwable) { privateFiles.remove(name) {}; throw e }
        scope.launch {
            try {
                val result = parseKitsSongJob(action, OfficialSongPlugins.call(context, binding, "create", buildJsonObject {
                    put("action", action); put("name", name); voiceId?.let { put("voiceId", it) }
                }))
                recordKits(projectId, job.id, result)
                if(result.status == "success") saveKitsFiles(projectId, job.id, result)
                else if(result.status == "running") pollKits(projectId, job.id)
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                val rejected = e is SongProviderHttpError && e.status in setOf(400, 401, 403, 404, 413, 415, 422, 429)
                store.updateJob(projectId, job.id) { it.copy(state = if(rejected) "error" else "unknown", detail = report(e)) }
            } finally { runCatching { privateFiles.remove(name) {} } }
        }
    }
    private fun recordKits(projectId: String, jobId: String, result: KitsJobResult) {
        store.updateJob(projectId, jobId) {
            if(it.state == "success" && result.status == "running") return@updateJob it
            it.copy(externalId = result.id, state = result.status,
            detail = if(result.status == "running") "Kits正在处理，可稍后查询同一任务" else if(result.status == "success") "处理完成，请保存音轨；服务商下载地址会过期" else "Kits任务${result.status}",
            result = buildJsonObject { put("files", JsonArray(result.files.map { f -> buildJsonObject { put("role", f.role.name); put("url", f.url) } })) }.toString(), urls = result.files.map { it.url }) }
    }
    suspend fun queryKits(projectId: String, jobId: String) = withContext(Dispatchers.IO) {
        val job = store.get(projectId).jobs.first { it.id == jobId }
        check(job.provider == "kits"); val id = job.externalId ?: error("没有任务ID，请先在Kits官网核对提交结果")
        val result = queryPluginJob(job)
        recordKits(projectId, jobId, result)
        if(result.status == "success") saveKitsFiles(projectId, jobId, result)
        else if(result.status == "running") pollKits(projectId, jobId)
    }
    private fun pollKits(projectId: String, jobId: String) {
        synchronized(polling) {
            if(polling[jobId]?.isActive == true) return
            polling[jobId] = scope.launch {
                try {
                    pollSlots.withPermit {
                        repeat(240) {
                            if(!jobPluginLive(store.get(projectId).jobs.first { it.id == jobId })) return@withPermit
                            delay(15_000)
                            val job = store.get(projectId).jobs.first { it.id == jobId }
                            if(job.state != "running" || job.externalId == null || !jobPluginLive(job)) return@withPermit
                            val result = try { queryPluginJob(job) }
                            catch(e: CancellationException) { throw e }
                            catch(e: Exception) {
                                store.updateJob(projectId, jobId) { it.copy(detail = "自动查询已暂停，可稍后查询同一任务；没有重新提交") }
                                return@withPermit
                            }
                            recordKits(projectId, jobId, result)
                            if(result.status == "success") { saveKitsFiles(projectId, jobId, result); return@withPermit }
                            if(result.status != "running") return@withPermit
                        }
                        store.updateJob(projectId, jobId) { it.copy(detail = "任务仍在处理，可稍后继续查询同一任务") }
                    }
                } finally { polling.remove(jobId) }
            }
        }
    }
    private suspend fun saveKitsFiles(projectId: String, jobId: String, result: KitsJobResult) {
        if(!jobPluginLive(store.get(projectId).jobs.first { it.id == jobId }) || result.files.isEmpty()) return
        try {
            for(remote in result.files) {
                if(!jobPluginLive(store.get(projectId).jobs.first { it.id == jobId })) return
                // Stable job + role, not the expiring URL. File and receipt are committed together.
                val job = store.get(projectId).jobs.first { it.id == jobId }
                if(remote.role.name in job.savedDownloads) continue
                download(projectId, remote.role, remote.url, jobId) { check(jobPluginLive(store.get(projectId).jobs.first { it.id == jobId })) { "歌曲插件已关闭" } }
            }
            store.updateJob(projectId, jobId) { it.copy(detail = "处理完成，音轨已保存到本机项目") }
        } catch(e: CancellationException) { throw e }
        catch(e: Exception) { store.updateJob(projectId, jobId) { it.copy(detail = "处理已完成，音轨下载未完成，可在下方重新保存或查询刷新地址") } }
    }
    suspend fun attachKitsJob(projectId: String, jobId: String, externalId: String) = withContext(Dispatchers.IO) {
        val job = store.get(projectId).jobs.first { it.id == jobId }; check(job.provider == "kits")
        // Read the explicitly supplied job first; no new paid submission is made.
        val result = queryPluginJob(job.copy(externalId = externalId))
        recordKits(projectId, jobId, result)
        if(result.status == "success") saveKitsFiles(projectId, jobId, result)
        else if(result.status == "running") pollKits(projectId, jobId)
    }
    suspend fun mix(projectId: String, backingId: String, vocalId: String, backingGain: Float, vocalGain: Float, offsetMs: Int) = withContext(Dispatchers.IO) {
        val project = store.get(projectId)
        val back = project.files.firstOrNull { it.id == backingId } ?: error("请选择伴奏")
        val voice = project.files.firstOrNull { it.id == vocalId } ?: error("请选择人声")
        check(back.id != voice.id) { "伴奏和人声需要选择不同音轨" }
        val duration = maxOf(back.durationMs, voice.durationMs)
        require(duration <= 20 * 60 * 1000L) { "本机混音目前支持20分钟以内的音轨" }
        val needed = duration * SONG_MIX_RATE * 4 / 1000 * 3 + 32L * 1024 * 1024
        require(context.cacheDir.usableSpace >= needed) { "本机空间不足，请先释放一些空间再合成" }
        val job = store.begin(projectId, SongJob(provider = "local", action = "mix", detail = "正在准备音轨"))
        scope.launch {
            val backing = scratch("backing", ".pcm"); val vocals = scratch("vocals", ".pcm"); val output = scratch("mix", ".wav")
            try {
                store.updateJob(projectId, job.id) { it.copy(detail = "正在解码伴奏") }; decodeSongPcm(store.audio(back), backing)
                store.updateJob(projectId, job.id) { it.copy(detail = "正在解码人声") }; decodeSongPcm(store.audio(voice), vocals)
                store.updateJob(projectId, job.id) { it.copy(detail = "正在对齐合成") }
                val coroutine = currentCoroutineContext()
                val result = mixSongPcm(backing, vocals, output, backingGain, vocalGain, offsetMs) { coroutine.ensureActive() }
                keepFile(projectId, SongFileRole.FINAL, output, "${project.title}.wav")
                store.updateJob(projectId, job.id) { it.copy(state = "success", detail = if(result.normalisation < .999) "合成完成，已共同降低峰值以避免破音；原音轨保留" else "合成完成，原音轨保留") }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { store.updateJob(projectId, job.id) { it.copy(state = "error", detail = report(e)) } }
            finally { backing.delete(); vocals.delete(); output.delete() }
        }
    }
    suspend fun ensureSuno(owner: String, settings: SettingsStore): McpServerConfig = withContext(Dispatchers.IO) {
        val binding = OfficialSongPlugins.require(context, owner, "suno")
        OfficialSongPlugins.call(context, binding, "connection", buildJsonObject { put("action", "connect") })
        val id = OfficialSongPlugins.serverId(context, binding)
        settings.settingsFlow.value.mcpServers.first { it.id.toString() == id }
    }
    suspend fun submitSuno(projectId: String, settings: SettingsStore, manager: McpManager, serverId: Uuid, selectedTool: McpTool, args: JsonObject) = withContext(Dispatchers.IO) {
        val binding = OfficialSongPlugins.require(context, store.get(projectId).owner, "suno")
        check(OfficialSongPlugins.serverId(context, binding) == serverId.toString()) { "Suno连接不属于此插件" }
        val current = settings.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId && isOfficialSuno(it) && it.commonOptions.enable } ?: error("Suno连接已关闭或更改")
        check(current.commonOptions.tools.any { it == selectedTool && it.enable }) { "Suno能力清单已更新，请重新选择" }
        val schema = selectedTool.inputSchema as? InputSchema.Obj ?: error("此工具没有可编辑的参数说明")
        val objectSchema = buildJsonObject { put("type", "object"); put("properties", schema.properties); put("required", JsonArray(schema.required.orEmpty().map(::JsonPrimitive))) }
        try { PluginSchema.validateArguments(objectSchema, args) } catch(e: IllegalArgumentException) { error("请按Suno显示的字段填写完整参数") }
        check(manager.getClient(current) != null) { "Suno尚未连通，请先完成登录并刷新连接" }
        val job = store.begin(projectId, SongJob(provider = "suno", action = selectedTool.name, plugin = binding, serverId = serverId.toString(), toolName = selectedTool.name))
        scope.launch {
            try {
                val fresh = settings.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId }
                check(fresh != null && fresh.commonOptions.enable && isOfficialSuno(fresh) && fresh.commonOptions.tools.any { it == selectedTool && it.enable }) { "Suno连接或能力已改变" }
                val result = OfficialSongPlugins.call(context, binding, "call", buildJsonObject { put("name", selectedTool.name); put("arguments", args) })
                val text = buildString { result["structured"]?.let { append(it.toString()).append('\n') }; append(result["text"]?.jsonPrimitive?.content.orEmpty()) }.take(200_000)
                val failed = result["is_error"]?.jsonPrimitive?.booleanOrNull == true
                store.updateJob(projectId, job.id) { it.copy(state = if(failed) "error" else "received", result = text,
                    urls = songResultUrls(text), detail = if(failed) "Suno返回了错误，请查看回执" else "Suno回执已保存。是否生成完成以回执为准；可查询原任务或保存返回的音频") }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { store.updateJob(projectId, job.id) { it.copy(state = "unknown", detail = "未取得完整Suno回执，请先到Suno作品库核对，不要重复提交") } }
        }
    }
    companion object {
        private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "flac", "m4a", "aac", "ogg", "opus", "webm", "audio", "mp4")
        @Volatile private var instance: SongCreationRuntime? = null
        fun get(context: Context): SongCreationRuntime = instance ?: synchronized(this) {
            instance ?: SongCreationRuntime(context.applicationContext).also { instance = it }
        }
        fun isOfficialSuno(server: McpServerConfig): Boolean = runCatching {
            val uri = java.net.URI(server.serverUrl)
            uri.scheme == "https" && uri.host == "api.suno.com" && uri.port in setOf(-1, 443) && uri.path.trimEnd('/') == "/mcp" && uri.rawQuery == null && uri.userInfo == null
        }.getOrDefault(false)
    }
}
