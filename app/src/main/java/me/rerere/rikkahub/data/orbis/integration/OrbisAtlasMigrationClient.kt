package me.rerere.rikkahub.data.orbis.integration

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.cloudtools.cloudReadBounded
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink

internal const val MIGRATION_MAX_BYTES = 4 * 1024 * 1024
internal val migrationChatFormats = setOf("json", "jsonl", "txt", "md")
internal val migrationLibraryFormats = migrationChatFormats + "zip"

internal class MigrationProblem(message: String, val rejected: Boolean = false) : IOException(message)
/** Immutable so editing a draft never changes either of the server recommendations. */
internal class MigrationPrompts(private val chat: String, private val library: String) {
    operator fun get(isLibrary: Boolean) = if (isLibrary) library else chat
    fun edited(isLibrary: Boolean, text: String) =
        if (isLibrary) MigrationPrompts(chat, text) else MigrationPrompts(text, library)
}

internal class MigrationOptions(val recommended: MigrationPrompts, val maxBytes: Int,
    val chatPreview: ChatPreviewOptions? = null)
internal class MigrationStatus(
    val id: String,
    val phase: String,
    val total: Int,
    val completed: Int,
    val stored: Int,
    val skipped: Int,
    val failed: Int,
    val unknown: Int,
    val error: String,
    val details: List<String>,
) {
    val inProgress get() = phase == "reading" || phase == "running"
}

private fun migrationUrl(text: String, target: Boolean = false, export: Boolean = false): String {
    val value = text.trim()
    val uri = runCatching { URI(value) }.getOrNull()
    if (uri == null || value.length > 2048 || uri.host == null || uri.rawUserInfo != null ||
        uri.rawFragment != null || (!export && uri.rawQuery != null) ||
        uri.port !in -1..65535 || uri.port == 0 ||
        (uri.scheme != "https" && !(target && uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]"))))
        throw MigrationProblem("请填写 HTTPS 服务地址，凭据单独填写。")
    if (!target) return value
    val path = uri.rawPath.orEmpty()
    if ('%' in path || "//" in path || path.split('/').any { it == "." || it == ".." })
        throw MigrationProblem("请检查 ST 网关路径。")
    return runCatching { normalizeOrbisIntegrationUrl(value).removeSuffix("/v1") }
        .getOrElse { throw MigrationProblem("请检查 ST 网关地址。") }
}

/** In-memory only. Construct just the selected source, never an inactive field from another mode. */
internal class MigrationInput(
    val library: Boolean, val byDay: Boolean, val kind: String, val format: String,
    val file: ByteArray?, val field: String, val sourceUrl: String, val sourceKey: String,
    val modelUrl: String, val modelId: String, val modelKey: String, val prompt: String,
    val preview: ChatPreview? = null, val selected: Set<Int> = emptySet(),
) {
    fun validate(maxBytes: Int) {
        if (!library && kind !in setOf("file", "preview")) throw MigrationProblem("请选择聊天记录文件。")
        if (kind == "preview") {
            if (library || preview == null || selected.isEmpty() || !preview.indices.containsAll(selected))
                throw MigrationProblem("请先读取会话，并勾选要整理的会话。")
        } else if (kind == "file") {
            if (file == null || file.isEmpty() || file.size > maxBytes)
                throw MigrationProblem("请选择非空文件，大小不超过 ${maxBytes / 1024} KB。")
            if (format !in (if (library) migrationLibraryFormats else migrationChatFormats))
                throw MigrationProblem("请检查文件格式。")
        } else {
            if (kind !in setOf("url", "ombre", "ombre_password")) throw MigrationProblem("请选择记忆来源。")
            migrationUrl(sourceUrl, export = kind == "url")
            if (kind != "url" && sourceKey.isBlank()) throw MigrationProblem("请填写 Ombre 读取凭据。")
        }
        migrationUrl(modelUrl)
        if (modelId.trim().length !in 1..200 || modelKey.isBlank()) throw MigrationProblem("请填写整理模型 ID 和 API Key。")
        if (kind != "file" && sourceKey.isNotBlank() && sourceKey.trim() == modelKey.trim())
            throw MigrationProblem("来源与整理模型请分别填写各自的凭据。")
        if (prompt.isBlank() || prompt.length > 8000) throw MigrationProblem("请填写 1 至 8000 字的整理提示词。")
    }

    fun body(id: String, maxBytes: Int): JsonObject {
        validate(maxBytes)
        return buildJsonObject {
            put("request_id", id)
            put("mode", if (library) "library" else "chat")
            put("group_by", if (byDay && !library) "day" else "event")
            put("timezone", ZoneId.systemDefault().id)
            put("consent", true)
            putJsonObject("source") {
                put("kind", kind)
                put("read_consent", true)
                if (kind == "preview") {
                    put("upload_id", checkNotNull(preview).uploadId)
                    putJsonArray("selected") { selected.sorted().forEach { add(it) } }
                } else if (kind == "file") {
                    put("format", format)
                    put("base64", Base64.getEncoder().encodeToString(checkNotNull(file)))
                } else {
                    put("url", sourceUrl.trim())
                    put("key", if (kind == "ombre_password") sourceKey else sourceKey.trim())
                    if (kind == "url") put("format", format)
                }
                if (library && kind in setOf("file", "url") && format in setOf("json", "jsonl"))
                    put("text_field", field.trim().ifEmpty { "content" })
            }
            putJsonObject("model") {
                put("url", modelUrl.trim())
                put("key", modelKey.trim())
                put("model", modelId.trim())
                put("prompt", prompt)
            }
        }
    }
}

/** Separate human control channel. Only GET status is polled, never a write. */
internal class OrbisAtlasMigrationClient(address: String, humanToken: String) {
    val root = migrationUrl(address, target = true)
    private val token = runCatching { validateOrbisIntegrationToken(humanToken) }
        .getOrNull()?.takeUnless { it.startsWith("orb_atlas_") || root.contains(it) }
        ?: throw MigrationProblem("请填写 ST 人类令牌 STBRAIN_HUMAN_TOKEN。")

    private val http = OrbisAtlasBootstrapClient().client.newBuilder()
        .callTimeout(60, TimeUnit.SECONDS).writeTimeout(45, TimeUnit.SECONDS).build()

    suspend fun options(): MigrationOptions {
        val json = request("options")
        return decoded {
            val templates = json["default_prompts"]?.jsonObject
            fun template(mode: String): String {
                val text = if (templates != null && mode in templates) templates.bootstrapString(mode)
                    else json.bootstrapString("default_prompt")
                require(text.isNotBlank() && text.length <= 8000)
                return text
            }
            MigrationOptions(MigrationPrompts(template("chat"), template("library")),
                json.getValue("max_bytes").jsonPrimitive.int.also { require(it in 1..MIGRATION_MAX_BYTES) },
                json["chat_preview"]?.let { ChatPreviewOptions.decode(it.jsonObject) })
        }
    }

    suspend fun preview(options: ChatPreviewOptions, format: String, length: Long?, cacheDir: File,
        open: () -> InputStream?): ChatPreview = withContext(Dispatchers.IO) {
        if (format !in options.formats) throw MigrationProblem("请选择此 ST 支持的文件格式。")
        withChatUpload(length, options.uploadLimit(format), cacheDir, open) { upload ->
            val json = request("preview/$format", upload = upload)
            decoded { ChatPreview.decode(json) }
        }
    }

    suspend fun discard(preview: ChatPreview) {
        val result = request("discard", buildJsonObject { put("upload_id", preview.uploadId) })
        decoded { require(result["ok"] == JsonPrimitive(true)) }
    }

    suspend fun start(input: MigrationInput, maxBytes: Int, id: String): MigrationStatus = withContext(Dispatchers.IO) {
        if (token == input.modelKey.trim() || input.kind != "file" && token == input.sourceKey.trim())
            throw MigrationProblem("整理模型和来源请使用各自的独立凭据。", rejected = true)
        statusOf(request("start", input.body(id, maxBytes)), id)
    }

    suspend fun status(): MigrationStatus = statusOf(request("status"))
    suspend fun cancel(id: String): MigrationStatus =
        statusOf(request("cancel", buildJsonObject { put("request_id", id) }), id)

    private fun statusOf(json: JsonObject, expected: String? = null) = decoded {
        fun count(key: String) = json.getValue(key).jsonPrimitive.int.also { require(it >= 0) }
        val id = json["request_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val phase = json.bootstrapString("phase")
        require(phase in setOf("idle", "reading", "running", "done", "cancelled", "failed"))
        require(expected == null || expected == id)
        if (phase != "idle") require(UUID.fromString(id).toString() == id)
        val details = json["details"]?.jsonArray.orEmpty().map {
            val row = it.jsonObject
            "第 ${row.getValue("index").jsonPrimitive.int} 批 · ${row.bootstrapString("code").take(150)}"
        }
        MigrationStatus(id, phase, count("total"), count("completed"), count("stored"), count("skipped"),
            count("failed"), count("unknown"), json["error"]?.jsonPrimitive?.contentOrNull.orEmpty().take(300), details)
    }

    private inline fun <T> decoded(block: () -> T): T = try { block() } catch (_: Exception) {
        throw MigrationProblem("ST 回执格式有变化，请重新查询进度。")
    }

    private suspend fun request(action: String, payload: JsonObject? = null, upload: RequestBody? = null): JsonObject {
        val builder = Request.Builder().url("$root/v1/st/migration/$action")
            .header("Accept", "application/json").header("Authorization", "Bearer $token")
        if (upload != null) builder.post(upload)
        else if (payload != null) {
            val raw = payload.toString().toByteArray()
            builder.post(object : RequestBody() {
                override fun contentType() = "application/json; charset=utf-8".toMediaType()
                override fun contentLength() = raw.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(raw) }
            })
        }
        val transport = if (upload == null) http else http.newBuilder().callTimeout(15, TimeUnit.MINUTES)
            .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()
        val call = transport.newCall(builder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e as? MigrationProblem
                        ?: MigrationProblem(if (upload == null) "连接中断，请重新查询进度。" else "上传中断，请重新读取会话。"))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            when (it.code) {
                                401, 403 -> throw MigrationProblem("请核对 ST 人类令牌和网关地址。")
                                404, 405 -> throw MigrationProblem("此 ST 地址未提供迁移接口，请检查地址和版本。")
                                413 -> throw MigrationProblem("文件超过服务限制，请分批导入。", rejected = true)
                                409 -> throw MigrationProblem("ST 已切换到其他批次，关闭后重新连接可查看最新进度。")
                            }
                            require(it.body.contentType()?.subtype == "json")
                            val text = it.body.byteStream().use { stream ->
                                stream.cloudReadBounded(if (upload == null) 512 * 1024 else 2 * 1024 * 1024)
                            }
                                .decodeToString(throwOnInvalidSequence = true)
                            require(!text.contains(token))
                            val value = Json.parseToJsonElement(text).jsonObject
                            if (!it.isSuccessful) throw MigrationProblem(value.bootstrapString("error").take(200),
                                rejected = it.code == 400 || it.code == 422)
                            value
                        }
                    }
                    if (continuation.isActive) result.fold({ continuation.resume(it) }, {
                        continuation.resumeWithException(it as? MigrationProblem ?: MigrationProblem("未取得有效回执，请重新查询进度。"))
                    })
                }
            })
        }
    }
}
