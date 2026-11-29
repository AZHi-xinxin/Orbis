package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.GeneratedZipArchive
import org.koin.java.KoinJavaComponent.getKoin

internal data class SavedGeneratedZip(val id: Long, val document: UIMessagePart.Document)

internal fun createOrbisZipCreateTool(
    context: Context, owner: String, conversation: String, scopeCurrent: suspend () -> Boolean,
): Tool {
    val files = getKoin().get<FilesManager>()
    return createOrbisZipCreateTool(owner, conversation, scopeCurrent,
        save = { archive ->
            val saved = files.saveManagedFromBytes(FileFolders.UPLOAD, archive.bytes, archive.name, "application/zip")
            SavedGeneratedZip(saved.id, UIMessagePart.Document(files.getFile(saved).toUri().toString(), archive.name, "application/zip"))
        }, discard = { saved -> check(files.delete(saved.id)) { "new_zip_cleanup_failed" } })
}

/** The caller binds the current run's assistant/conversation, never whichever tab is selected later. */
internal fun createOrbisZipCreateTool(
    owner: String, conversation: String, scopeCurrent: suspend () -> Boolean,
    save: suspend (GeneratedZipArchive.Result) -> SavedGeneratedZip,
    discard: suspend (SavedGeneratedZip) -> Unit,
): Tool = Tool(
    name = "orbis_zip_create",
    description = "把你写好的文字文件打包为真实 ZIP 附件，成功后人类可在聊天中打开或保存。name 为 ZIP 文件名，省略 .zip 会自动补全，支持中文；files 为 [{path,text}]，path 仅为包内相对路径，支持 txt/md/html/json/code 等 UTF-8 文本，不读取手机路径，不执行内容、不上传、不自动写公共目录。最多128项、单项2MiB、总正文及ZIP各8MiB。成功后不用再贴文件正文或虚构下载链接。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("name", buildJsonObject { put("type", "string"); put("maxLength", 128) })
        put("files", buildJsonObject {
            put("type", "array"); put("minItems", 1); put("maxItems", GeneratedZipArchive.MAX_ENTRIES)
            put("items", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("path", buildJsonObject { put("type", "string"); put("maxLength", 512) })
                    put("text", buildJsonObject { put("type", "string"); put("maxLength", GeneratedZipArchive.MAX_ENTRY_BYTES) })
                })
                put("required", buildJsonArray { add("path"); add("text") }); put("additionalProperties", false)
            })
        })
    }, required = listOf("name", "files")) },
    needsApproval = { false },
    hostApproval = HostToolApproval("orbis:zip_create:$owner:$conversation", "zip-text-artifact-v1", "生成文字 ZIP 附件"),
    execute = { arguments ->
        var saved: SavedGeneratedZip? = null
        try {
            currentCoroutineContext().ensureActive()
            check(owner.isNotBlank() && conversation.isNotBlank() && scopeCurrent()) { "zip_chat_scope_changed" }
            val args = arguments as? JsonObject ?: error("zip_invalid_arguments")
            fun JsonElement?.string(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("zip_string_required")
            val entries = args["files"] as? JsonArray ?: error("zip_files_required")
            require(entries.size in 1..GeneratedZipArchive.MAX_ENTRIES) { "zip_entry_count_limit" }
            val archive = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                GeneratedZipArchive.create(args["name"].string(), entries.map { value ->
                    val entry = value as? JsonObject ?: error("zip_file_object_required")
                    GeneratedZipArchive.TextFile(entry["path"].string(), entry["text"].string())
                }) { job.ensureActive() }
            }
            check(scopeCurrent()) { "zip_chat_scope_changed" }
            val committed = save(archive)
            saved = committed
            currentCoroutineContext().ensureActive()
            check(scopeCurrent()) { "zip_chat_scope_changed" }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("status", "created"); put("name", archive.name); put("entries", archive.entryCount)
                put("bytes", archive.bytes.size); put("saved_to_public_directory", false)
            }.toString()), committed.document)
        } catch (error: Throwable) {
            saved?.let { item -> withContext(NonCancellable + Dispatchers.IO) { discard(item) } }
            if (error is CancellationException) throw error
            if (error !is Exception) throw error
            listOf(UIMessagePart.Text(zipCreationFailure(error)))
        }
    },
)

/** Report the failing step, without echoing document bodies or private storage paths. */
internal fun zipCreationFailure(error: Exception): String {
    val known = mapOf(
        "zip_chat_scope_changed" to "原聊天已不存在或已换成其他助手，请在目标聊天重新生成。",
        "zip_invalid_arguments" to "参数应为包含 name 和 files 的对象。",
        "zip_string_required" to "name、path 和 text 必须是文本。",
        "zip_files_required" to "files 应为文件数组，每项包含 path 和 text。",
        "zip_file_object_required" to "files 中每项应为包含 path 和 text 的对象。",
        "zip_invalid_name" to "name 应是文件名，不要带目录。支持中文，省略 .zip 会自动补全。",
        "zip_invalid_text_path" to "包内 path 应是文本文件的相对路径，例如 说明.txt；不能是手机绝对路径或带 ../。",
        "zip_duplicate_path" to "包内有重复文件名，请修改 files 中对应的 path。",
        "zip_file_directory_conflict" to "包内有同名文件与目录，请修改对应的 path。",
        "zip_entry_count_limit" to "files 应包含 1 至 128 个文件。",
        "zip_text_invalid_or_too_large" to "正文含不支持的控制字符或单项超过 2 MiB。",
        "zip_entry_size_limit" to "单个文件的 UTF-8 正文超过 2 MiB。",
        "zip_total_size_limit" to "全部文件的 UTF-8 正文超过 8 MiB。",
        "zip_output_size_limit" to "生成的 ZIP 超过 8 MiB。",
    )
    val code = error.message?.takeIf { it in known } ?: when (error) {
        is java.nio.charset.CharacterCodingException -> "zip_invalid_utf8"
        is java.io.IOException -> "zip_storage_failed"
        else -> "zip_creation_failed"
    }
    val message = known[code] ?: when (code) {
        "zip_invalid_utf8" -> "正文含无法编码为 UTF-8 的字符，请修正后重试。"
        "zip_storage_failed" -> "写入附件失败，请检查手机剩余空间后重试。"
        else -> "生成附件失败，可重试；错误类型：${error.javaClass.simpleName}。"
    }
    return buildJsonObject { put("status", "error"); put("code", code); put("message", message) }.toString()
}
