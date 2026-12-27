package me.rerere.rikkahub.data.orbis.integration

import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.sync.importer.ArchiveCapacity
import me.rerere.rikkahub.data.sync.importer.ArchiveReadException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink

private const val MAX_PREVIEW_BYTES = 256L * ArchiveCapacity.MIB
private val supportedFormats = setOf("auto", "zip", "db", "json", "jsonl", "txt", "md")

internal fun uploadSize(bytes: Long): String = when {
    bytes % ArchiveCapacity.GIB == 0L -> "${bytes / ArchiveCapacity.GIB} GiB"
    bytes % ArchiveCapacity.MIB == 0L -> "${bytes / ArchiveCapacity.MIB} MiB"
    bytes % 1024L == 0L -> "${bytes / 1024} KiB"
    else -> "$bytes B"
}

internal class ChatPreviewOptions private constructor(
    val maxBytes: Long, val formats: List<String>, val frontends: List<String>, val ttlSeconds: Int,
    val maxDataBytes: Long?, val maxArchiveBytes: Long?, val maxDbBytes: Long?,
) {
    // Older ST versions advertise max_data_bytes only for the extracted content.
    fun uploadLimit(format: String): Long = when (format) {
        "auto", "zip" -> maxArchiveBytes ?: maxBytes
        "db" -> maxDbBytes ?: maxBytes
        else -> if (maxArchiveBytes != null || maxDbBytes != null) maxDataBytes ?: maxBytes else maxBytes
    }

    fun inferFormat(name: String): String {
        val ext = when (val suffix = name.substringAfterLast('.', "").lowercase()) {
            "sqlite", "sqlite3" -> "db"
            "markdown" -> "md"
            "ndjson" -> "jsonl"
            else -> suffix
        }
        return ext.takeIf { it in formats } ?: formats.firstOrNull { it == "auto" } ?: formats.first()
    }

    companion object {
        fun decode(value: JsonObject): ChatPreviewOptions {
            fun strings(key: String) = value.getValue(key).jsonArray.map {
                val s = it.jsonPrimitive
                require(s.isString && s.content.isNotBlank())
                s.content
            }.distinct()
            val formats = strings("formats").filter { it in supportedFormats }
            val maxBytes = value.getValue("max_bytes").jsonPrimitive.long
            val ttl = value.getValue("ttl_seconds").jsonPrimitive.int
            require(formats.isNotEmpty() && maxBytes in 1..MAX_PREVIEW_BYTES && ttl > 0)
            fun limit(key: String) = value[key]?.jsonPrimitive?.long?.also { require(it in 1..ArchiveCapacity.GIB) }
            return ChatPreviewOptions(maxBytes, formats, strings("frontends"), ttl,
                limit("max_data_bytes"), limit("max_archive_bytes"), limit("max_db_bytes"))
        }
    }
}

internal class PreviewSession(val index: Int, val title: String, val messages: Int)

internal class ChatPreview private constructor(
    val uploadId: String, val sourceType: String, val sessions: List<PreviewSession>,
) {
    val indices = sessions.map { it.index }.toSet()
    val initialSelection = if (sessions.size == 1) indices else emptySet()

    companion object {
        fun decode(json: JsonObject): ChatPreview {
            val upload = json.bootstrapString("upload_id")
            val uuid = UUID.fromString(upload)
            require(uuid.toString() == upload && uuid.version() == 4 && uuid.variant() == 2)
            val source = json.bootstrapString("source_type")
            val list = json.getValue("sessions").jsonArray
            require(source.isNotBlank() && list.size in 1..1000)
            val seen = mutableSetOf<Int>()
            val sessions = list.map {
                val row = it.jsonObject
                val index = row.getValue("index").jsonPrimitive.int
                val messages = row.getValue("messages").jsonPrimitive.int
                require(index >= 0 && seen.add(index) && messages >= 0)
                PreviewSession(index, row.bootstrapString("title").ifBlank { "未命名会话" }, messages)
            }
            return ChatPreview(upload, source, sessions)
        }
    }
}

/** Keep the upload one-shot and fixed-length, even for providers without OpenableColumns.SIZE. */
internal suspend fun <T> withChatUpload(
    length: Long?, limit: Long, cacheDir: File, open: () -> InputStream?, send: suspend (RequestBody) -> T,
): T {
    val context = currentCoroutineContext()
    fun copy(input: InputStream?, max: Long, write: (ByteArray, Int) -> Unit): Long {
        val stream = input ?: throw MigrationProblem("无法读取所选文件，请重新选择。")
        return stream.use {
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                context.ensureActive()
                val count = it.read(buffer)
                if (count == -1) break
                size += count
                if (count == 0 || size > max)
                    throw MigrationProblem("文件超过 ST 限制或长度已变化，请重新选择或拆分导出。")
                write(buffer, count)
            }
            size
        }
    }
    var cached: File? = null
    var reader: InputStream? = null
    try {
        val size = length ?: run {
            ArchiveCapacity.requireSpace(cacheDir.usableSpace)
            val tmp = File.createTempFile("atlas-", ".tmp", cacheDir)
            cached = tmp
            reader = tmp.inputStream()
            tmp.outputStream().use { out ->
                // Android keeps the two handles valid after unlink. No named
                // copy of a chat remains if the process dies during the upload.
                check(tmp.delete())
                cached = null
                copy(open(), limit) { bytes, n ->
                    ArchiveCapacity.requireSpace(cacheDir.usableSpace, n.toLong())
                    out.write(bytes, 0, n)
                }
            }
        }
        if (size !in 1..limit) throw MigrationProblem("请选非空文件，大小不超过 ${uploadSize(limit)}。")
        return send(object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                try {
                    val sent = copy(reader ?: open(), size) { bytes, n -> sink.write(bytes, 0, n) }
                    if (sent != size) throw MigrationProblem("文件长度已变化，请重新选择。")
                } catch (e: MigrationProblem) {
                    throw e
                } catch (_: Exception) {
                    throw MigrationProblem("文件上传中断，请检查文件权限和网络后重新读取。")
                }
            }
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: MigrationProblem) {
        throw e
    } catch (_: ArchiveReadException) {
        throw MigrationProblem("手机剩余空间不足，请腾出空间后重新读取。")
    } catch (_: Exception) {
        throw MigrationProblem("无法读取文件，请检查文件权限和手机剩余空间。")
    } finally {
        try { reader?.close() } finally { cached?.delete() }
    }
}
