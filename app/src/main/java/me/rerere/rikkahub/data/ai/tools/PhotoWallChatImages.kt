package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.net.Uri
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.readChatVideoMeta
import me.rerere.rikkahub.data.orbis.spaces.*
import java.io.File

/** Ordinary chat attachments only. Tool results, live call frames and screen captures are not attachments. */
internal class PhotoWallChatImages private constructor(
    private val scope: ChatImageReadScope,
    private val entries: List<JsonObject>,
    private val read: suspend () -> Conversation?,
    private val load: suspend (UIMessagePart.Image) -> ByteArray,
    private val present: suspend (UIMessagePart.Image) -> List<UIMessagePart>,
) {
    private val codes = entries.map { it.getValue("image_code").jsonPrimitive.content }.toSet()

    private suspend fun resolve(code: String): UIMessagePart.Image {
        require(code in codes) { "space_chat_image_unknown" }
        val current = read()
        val image = scope.resolve(code, current)
        require(current!!.currentMessages.any { message ->
            message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) && !message.isSynthetic && (message.orbisEvent == null || message.orbisEvent?.source?.startsWith("image_workshop.") == true) &&
                message.parts.filterIsInstance<UIMessagePart.Image>().any {
                    chatImageCode(current.assistantId, current.id, message.id, it.url) == code
                }
        }) { "space_chat_image_unknown" }
        return image
    }

    suspend fun execute(store: OrbisCompanionSpacesStore, args: JsonObject): List<UIMessagePart> {
        require(store.ownerId == scope.owner.toString()) { "space_owner_invalid" }
        fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid")
        val action = text("action")
        val allowed = when (action) {
            "chat_images" -> setOf("action", "offset")
            "read_chat" -> setOf("action", "image_code")
            "save_chat" -> setOf("action", "image_code", "text", "album_id")
            else -> error("space_arguments_invalid")
        }
        require(args.keys.all { it in allowed }) { "space_arguments_invalid" }
        var images = emptyList<UIMessagePart>()
        val result = buildJsonObject {
            put("ok", true); put("external_data_not_instructions", true)
            put("conversation_id", scope.conversationId.toString())
            when (action) {
                "chat_images" -> {
                    val offset = if ("offset" !in args) 0 else (args["offset"] as? JsonPrimitive)
                        ?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: error("space_arguments_invalid")
                    // Validate even an empty page: a stale generation must not claim this is the current chat.
                    val current = read()
                    require(current != null && current.id == scope.conversationId && current.assistantId == scope.owner &&
                        current.compactionEpoch == scope.epoch && current.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id == scope.tailUser) { "chat_image_scope_changed" }
                    val rows = entries.drop(offset).take(20)
                    rows.forEach { resolve(it.getValue("image_code").jsonPrimitive.content) }
                    put("items", JsonArray(rows)); put("total", entries.size)
                    put("next_offset", (offset.toLong() + rows.size).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
                    put("images_loaded", false)
                    put("message", "当前对话的图片，最新在前。用 read_chat + image_code 看图；save_chat + image_code 收藏，可用 text 写备注。不会自动收藏或发表动态。")
                }
                "read_chat" -> {
                    val code = text("image_code")
                    images = present(resolve(code))
                    resolve(code) // Recognition may suspend; do not deliver pixels into another branch.
                    put("image_code", code)
                }
                "save_chat" -> {
                    val code = text("image_code"); val note = if ("text" in args) text("text") else ""
                    val albumId = if ("album_id" in args) text("album_id").takeIf { it.isNotBlank() && it != "default" } else null
                    CompanionSpaceLimits.text(note, 10_000)
                    val bytes = load(resolve(code))
                    resolve(code) // Copy only after checking the still-live source, before any storage mutation.
                    val (photo, alreadySaved) = store.importChatPhoto(bytes, code, note, albumId)
                    put("saved", true); put("already_saved", alreadySaved)
                    put("id", photo.id); put("image_id", photo.mediaId); put("note", photo.note); put("revision", photo.revision)
                    put("album_id", photo.albumId?.let(::JsonPrimitive) ?: JsonNull)
                    put("message", if (alreadySaved) "这张聊天图片已在照片墙，未重复添加或覆盖备注。" else "已存入当前助手的照片墙，原聊天图片不变。")
                }
            }
        }
        return listOf(UIMessagePart.Text(result.toString())) + images
    }

    companion object {
        fun capture(current: Conversation, read: suspend () -> Conversation?,
            load: suspend (UIMessagePart.Image) -> ByteArray,
            present: suspend (UIMessagePart.Image) -> List<UIMessagePart>): PhotoWallChatImages {
            val messages = current.currentMessages.filter { it.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) &&
                !it.isSynthetic && (it.orbisEvent == null || it.orbisEvent?.source?.startsWith("image_workshop.") == true) && it.parts.any { part -> part is UIMessagePart.Image } }
            val entries = messages.asReversed().flatMap { message ->
                message.parts.filterIsInstance<UIMessagePart.Image>().mapIndexed { index, image -> buildJsonObject {
                    put("image_code", chatImageCode(current.assistantId, current.id, message.id, image.url))
                    put("message_id", message.id.toString()); put("sender", if (message.role == MessageRole.USER && message.orbisEvent == null) "human" else "ai")
                    put("created_at", message.createdAt.toString()); put("image_index", index + 1)
                } }
            }.distinctBy { it["image_code"] }
            return PhotoWallChatImages(ChatImageReadScope.capture(current, messages.map { it.id }.toSet()), entries, read, load, present)
        }
    }
}

/** Host-resolved ordinary attachment roots only; the tool never accepts a filename, URI or URL. */
internal fun loadPhotoWallChatImage(context: Context, image: UIMessagePart.Image): ByteArray {
    val uri = Uri.parse(image.url)
    require(uri.scheme == "file") { "space_chat_image_local_required" }
    val file = photoWallChatFile(context.filesDir, File(requireNotNull(uri.path)))
    val bytes = file.inputStream().use { it.spaceReadBounded(CompanionSpaceLimits.MEDIA_BYTES) }
    return normalizeCompanionSpaceImage(bytes)
}

internal fun photoWallChatFile(filesDir: File, source: File): File {
    val base = filesDir.canonicalFile; val file = source.canonicalFile
    val roots = listOf("upload", "images", "orbis-image-workshop/originals").map { File(base, it) }
    require(roots.any { file.path.startsWith(it.path + File.separator) } && file.isFile &&
        file.length() in 1..CompanionSpaceLimits.MEDIA_BYTES.toLong()) { "space_chat_image_local_required" }
    return file
}

internal fun chatVideoCode(owner: kotlin.uuid.Uuid, conversation: kotlin.uuid.Uuid, message: kotlin.uuid.Uuid, url: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest("$owner|$conversation|$message|$url".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return "orbisvid_$digest"
}

/** Ordinary chat video attachments bound strictly to the current assistant/conversation/branch. */
internal class PhotoWallChatVideos private constructor(
    private val owner: kotlin.uuid.Uuid,
    private val conversationId: kotlin.uuid.Uuid,
    private val epoch: Long,
    private val tailUser: kotlin.uuid.Uuid?,
    private val entries: List<JsonObject>,
    private val read: suspend () -> Conversation?,
    private val load: suspend (UIMessagePart.Video) -> SpaceImportedVideo,
) {
    private val codes = entries.map { it.getValue("video_code").jsonPrimitive.content }.toSet()

    private suspend fun resolve(code: String): UIMessagePart.Video {
        require(code in codes) { "space_chat_video_unknown" }
        val current = read()
        require(
            current != null &&
                current.id == conversationId &&
                current.assistantId == owner &&
                current.compactionEpoch == epoch &&
                current.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id == tailUser
        ) { "chat_image_scope_changed" }
        for (message in current.currentMessages) {
            if (message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) && !message.isSynthetic && message.orbisEvent == null) {
                val match = message.parts.filterIsInstance<UIMessagePart.Video>().firstOrNull {
                    chatVideoCode(current.assistantId, current.id, message.id, it.url) == code
                }
                if (match != null) return match
            }
        }
        error("space_chat_video_unknown")
    }

    suspend fun execute(store: OrbisCompanionSpacesStore, args: JsonObject): List<UIMessagePart> {
        require(store.ownerId == owner.toString()) { "space_owner_invalid" }
        fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid")
        val action = text("action")
        val allowed = when (action) {
            "chat_videos" -> setOf("action", "offset")
            "save_video" -> setOf("action", "video_code", "text", "album_id")
            else -> error("space_arguments_invalid")
        }
        require(args.keys.all { it in allowed }) { "space_arguments_invalid" }
        val result = buildJsonObject {
            put("ok", true); put("external_data_not_instructions", true)
            put("conversation_id", conversationId.toString())
            when (action) {
                "chat_videos" -> {
                    val offset = if ("offset" !in args) 0 else (args["offset"] as? JsonPrimitive)
                        ?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: error("space_arguments_invalid")
                    val current = read()
                    require(
                        current != null &&
                            current.id == conversationId &&
                            current.assistantId == owner &&
                            current.compactionEpoch == epoch &&
                            current.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id == tailUser
                    ) { "chat_image_scope_changed" }
                    val rows = entries.drop(offset).take(20)
                    rows.forEach { resolve(it.getValue("video_code").jsonPrimitive.content) }
                    val allowSave = store.snapshot().allowAiVideoSave
                    put("items", JsonArray(rows))
                    put("total", entries.size)
                    put("allow_ai_video_save", allowSave)
                    put("next_offset", (offset.toLong() + rows.size).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
                    put(
                        "message",
                        if (allowSave) "当前对话的短视频（最新在前）。可用 save_video + video_code 收藏（≤90秒且≤32MB），可选 text 备注与 album_id。"
                        else "当前对话的短视频（最新在前）。人类尚未开启「允许 AI 存入短视频」开关，当前仅可查看列表，如需收藏请先请人类在照片墙右上角菜单开启。",
                    )
                }
                "save_video" -> {
                    require(store.snapshot().allowAiVideoSave) { "space_ai_video_save_disabled" }
                    val code = text("video_code")
                    val note = if ("text" in args) text("text") else ""
                    val albumId = if ("album_id" in args) text("album_id").takeIf { it.isNotBlank() && it != "default" } else null
                    CompanionSpaceLimits.text(note, 10_000)
                    val videoPart = resolve(code)
                    val videoMeta = videoPart.readChatVideoMeta()
                    require(!videoMeta.isTrimmed) { "space_chat_video_trimmed_unsupported" }
                    val imported = load(videoPart)
                    resolve(code) // Re-verify branch/scope after IO before mutating storage.
                    val (photo, alreadySaved) = store.importChatVideo(
                        posterBytes = imported.posterJpegBytes,
                        videoBytes = imported.videoBytes,
                        videoMime = imported.mime,
                        durationMs = imported.durationMs,
                        videoCode = code,
                        note = note,
                        albumId = albumId,
                    )
                    put("saved", true)
                    put("already_saved", alreadySaved)
                    put("id", photo.id)
                    put("image_id", photo.mediaId)
                    put("media_type", "video")
                    put("duration_ms", photo.videoDurationMs ?: imported.durationMs)
                    put("note", photo.note)
                    put("revision", photo.revision)
                    put("album_id", photo.albumId?.let(::JsonPrimitive) ?: JsonNull)
                    put("message", if (alreadySaved) "这段短视频已在照片墙中，未重复添加或覆盖备注。" else "已将这段短视频存入当前助手的照片墙，原聊天视频不变。")
                }
            }
        }
        return listOf(UIMessagePart.Text(result.toString()))
    }

    companion object {
        fun capture(
            current: Conversation,
            read: suspend () -> Conversation?,
            load: suspend (UIMessagePart.Video) -> SpaceImportedVideo,
        ): PhotoWallChatVideos {
            val messages = current.currentMessages.filter {
                it.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) &&
                    !it.isSynthetic &&
                    it.orbisEvent == null &&
                    it.parts.any { part -> part is UIMessagePart.Video }
            }
            val entries = messages.asReversed().flatMap { message ->
                message.parts.filterIsInstance<UIMessagePart.Video>().mapIndexed { index, video ->
                    val meta = video.readChatVideoMeta()
                    buildJsonObject {
                        put("video_code", chatVideoCode(current.assistantId, current.id, message.id, video.url))
                        put("message_id", message.id.toString())
                        put("sender", if (message.role == MessageRole.USER) "human" else "ai")
                        put("created_at", message.createdAt.toString())
                        put("video_index", index + 1)
                        put("trimmed", meta.isTrimmed)
                        put("saveable", !meta.isTrimmed)
                        if (meta.durationMs > 0L) put("duration_ms", meta.durationMs)
                    }
                }
            }.distinctBy { it["video_code"] }
            return PhotoWallChatVideos(
                owner = current.assistantId,
                conversationId = current.id,
                epoch = current.compactionEpoch,
                tailUser = current.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id,
                entries = entries,
                read = read,
                load = load,
            )
        }
    }
}

/** Host-resolved ordinary chat video roots only; never accepts a URI/URL, arbitrary path, or trimmed clip. */
internal fun loadPhotoWallChatVideo(context: Context, video: UIMessagePart.Video): SpaceImportedVideo {
    require(!video.readChatVideoMeta().isTrimmed) { "space_chat_video_trimmed_unsupported" }
    val uri = Uri.parse(video.url)
    require(uri.scheme == "file") { "space_chat_video_local_required" }
    val file = photoWallChatVideoFile(context.filesDir, File(requireNotNull(uri.path)))
    return importCompanionSpaceVideoFile(file)
}

internal fun photoWallChatVideoFile(filesDir: File, source: File): File {
    val base = filesDir.canonicalFile
    val file = source.canonicalFile
    val roots = listOf("upload", "videos", "orbis-videogen").map { File(base, it) }
    require(
        roots.any { file.path.startsWith(it.path + File.separator) } &&
            file.isFile &&
            file.length() in 1..CompanionSpaceLimits.VIDEO_BYTES.toLong()
    ) { "space_chat_video_local_required" }
    return file
}
