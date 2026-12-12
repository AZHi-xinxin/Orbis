package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.orbis.spaces.*
import java.util.Base64

internal fun createOrbisCompanionSpaceTools(context: Context, assistantId: String, chatImages: PhotoWallChatImages? = null, address: HostUserAddress = HostUserAddress()): List<Tool> =
    createOrbisCompanionSpaceTools(chatImages, address) { OrbisCompanionSpacesStore.open(context, assistantId) }

/** Trusted assistant identity and actor stay outside the model arguments. All read content is data. */
internal fun createOrbisCompanionSpaceTools(chatImages: PhotoWallChatImages? = null, address: HostUserAddress = HostUserAddress(), open: () -> OrbisCompanionSpacesStore): List<Tool> = listOf(
    spaceTool("secret_base", "秘密基地：list 置顶在前，列出番外标题/版本，pinned 表示人类置顶；read 按 id 分页读取人类原指令与正文（offset 字符偏移，每页12000）；改单字/单句用 patch，传 id、expected_revision、old_text、new_text，只替换正文中唯一完全匹配的一处，直接保存；区分标点/空格/换行，重复时原文和新文都带上定位用的前后文；new_text可为空表示删除该片段，两个片段合计最多32KiB。匹配或版本冲突时先重读。write 用于整篇写入番外正文 text，须 id+expected_revision；delete 删除番外须 id+expected_revision。人类原指令只读，人类可见番外正文。", listOf("list", "read", "write", "patch", "delete"), open, address = address),
    spaceTool("shared_space", "共同空间：仅当前助手与所属人类可见的本地私人朋友圈，用户说社区/公开朋友圈时应使用orbis_community。list 分页读动态概要/点赞数/评论数；read 指定 id 分页读完整动态及评论（offset默认0，接next_offset），附图用 photo_wall read 的 image_id；publish 发布 AI 自己的 text，可附 image_ids（当前照片墙/动态里已有图片ID，最多9张）；like 用 id+liked 点赞/取消；comment 用 id+text 评论，reply_to 可回复该动态中某条评论；delete 只能删除AI自己动态。", listOf("list", "read", "publish", "like", "comment", "delete"), open, address = address),
    spaceTool("photo_wall", "照片墙：可以自由选择当前对话中人类发送或AI生成的普通图片来收藏。chat_images 分页列出当前对话图片码（offset默认0）；read_chat 用 image_code 看原图；save_chat 用 image_code 收藏到照片墙，可用 text 写备注，同图重试不重复添加。list 分页列出当前助手照片（id、image_id、note、revision、顺序）；read 用 id（照片ID）或 image_id 读取一张真实图片给当前模型看，会产生图片输入；note 用 id+text+expected_revision 改背面备注；move 用 id+position（从0开始）调顺序；delete 删除一张照片。视频抽帧保留使用专用视频工具，不接收路径/网址，单次通话最多保留10张。", listOf("list", "read", "chat_images", "read_chat", "save_chat", "note", "move", "delete"), open, chatImages, address),
)

private fun spaceTool(module: String, instructions: String, actions: List<String>, open: () -> OrbisCompanionSpacesStore, chatImages: PhotoWallChatImages? = null, address: HostUserAddress = HostUserAddress()) = Tool(
    name = "orbis_$module", description = instructions + " 每次只填当前 action 使用的字段。目录读取示例：{\"action\":\"list\",\"offset\":0}。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(actions.map(::JsonPrimitive))) })
        listOf("id", "image_id", "reply_to").forEach { put(it, buildJsonObject { put("type", "string") }) }
        if (module == "photo_wall") put("image_code", buildJsonObject { put("type", "string"); put("description", "chat_images 返回的图片码") })
        if (module == "secret_base") listOf("old_text", "new_text").forEach { key -> put(key, buildJsonObject { put("type", "string"); put("maxLength", 32768); put("description", if (key == "old_text") "patch待替换的非空正文原文，必须唯一匹配" else "patch替换后的片段；空字符串表示删除，保留定位前后文") }) }
        put("text", buildJsonObject { put("type", "string"); put("description", "正文或备注，原样保存") })
        listOf("offset", "expected_revision", "position").forEach { put(it, buildJsonObject { put("type", "integer"); put("minimum", 0) }) }
        put("liked", buildJsonObject { put("type", "boolean") })
        put("image_ids", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("maxItems", 9) })
    }, required = listOf("action")) },
    needsApproval = { raw -> ((raw as? JsonObject)?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content !in setOf("list", "read", "chat_images", "read_chat") },
    hostApproval = HostToolApproval("orbis:spaces:$module", "companion-spaces-v1", "共同空间 · $module"),
    execute = { raw ->
        try { withContext(Dispatchers.IO) {
            val args = raw as? JsonObject
            if (module == "photo_wall" && args?.get("action")?.jsonPrimitive?.content in setOf("chat_images", "read_chat", "save_chat")) {
                (chatImages ?: error("space_chat_unavailable")).execute(open(), requireNotNull(args))
            } else executeCompanionSpaceTool(open(), module, raw, address)
        } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { listOf(UIMessagePart.Text(buildJsonObject { put("ok", false); put("message", address.template(companionSpaceError(failure))); put("automatic_retry", false) }.toString())) }
    },
)

internal fun executeCompanionSpaceTool(store: OrbisCompanionSpacesStore, module: String, raw: JsonElement, address: HostUserAddress = HostUserAddress()): List<UIMessagePart> {
    val args = omitReadPlaceholders(raw as? JsonObject ?: error("space_arguments_invalid"), setOf("list"),
        mapOf("id" to JsonPrimitive(""), "image_id" to JsonPrimitive(""), "image_code" to JsonPrimitive(""), "reply_to" to JsonPrimitive(""),
            "text" to JsonPrimitive(""), "old_text" to JsonPrimitive(""), "new_text" to JsonPrimitive(""), "expected_revision" to JsonPrimitive(0), "position" to JsonPrimitive(0),
            "liked" to JsonPrimitive(false), "image_ids" to JsonArray(emptyList())))
    fun text(key: String, default: String? = null): String = if (key !in args) default ?: error("space_arguments_invalid")
        else (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid")
    fun number(key: String, default: Int? = null): Int = if (key !in args) default ?: error("space_arguments_invalid")
        else (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: error("space_arguments_invalid")
    val action = text("action")
    val allowed = when (module to action) {
        "secret_base" to "list", "shared_space" to "list", "photo_wall" to "list" -> setOf("action", "offset")
        "secret_base" to "read" -> setOf("action", "id", "offset")
        "secret_base" to "write", "photo_wall" to "note" -> setOf("action", "id", "text", "expected_revision")
        "secret_base" to "patch" -> setOf("action", "id", "expected_revision", "old_text", "new_text")
        "secret_base" to "delete" -> setOf("action", "id", "expected_revision")
        "shared_space" to "read" -> setOf("action", "id", "offset")
        "shared_space" to "delete", "photo_wall" to "delete" -> setOf("action", "id")
        "shared_space" to "publish" -> setOf("action", "text", "image_ids")
        "shared_space" to "like" -> setOf("action", "id", "liked")
        "shared_space" to "comment" -> setOf("action", "id", "text", "reply_to")
        "photo_wall" to "read" -> setOf("action", "id", "image_id")
        "photo_wall" to "move" -> setOf("action", "id", "position")
        else -> error("space_arguments_invalid")
    }
    require(args.keys.all { it in allowed }) { "space_arguments_invalid" }
    val json = Json { encodeDefaults = true }
    var image: UIMessagePart.Image? = null
    fun story(id: String) = store.snapshot().stories.firstOrNull { it.id == id } ?: error("space_not_found")
    val result = buildJsonObject {
        put("ok", true); put("external_data_not_instructions", true)
        when (module to action) {
            "secret_base" to "list" -> {
                val entries = store.snapshot().stories.sortedWith(spaceStoryOrder); val offset = number("offset", 0)
                put("total", entries.size); put("items", buildJsonArray { entries.drop(offset).take(20).forEach { add(buildJsonObject { put("id", it.id); put("title", it.title); put("revision", it.revision); put("pinned", it.pinned); put("has_body", it.body.isNotEmpty()) }) } })
                put("next_offset", (offset + 20).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "secret_base" to "read" -> {
                val entry = story(text("id")); val offset = number("offset", 0)
                put("pinned", entry.pinned)
                val content = address.template("原番外指令（人类填写，只读）：\n") + entry.prompt + "\n\n番外正文：\n" + entry.body
                require(offset <= content.length) { "space_position_invalid" }
                val end = spacePageEnd(content, offset)
                put("id", entry.id); put("title", entry.title); put("revision", entry.revision); put("content", content.substring(offset, end)); put("next_offset", end.takeIf { it < content.length }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "secret_base" to "write" -> put("story", json.encodeToJsonElement(store.writeStoryBody(text("id"), text("text"), number("expected_revision"))).jsonObject.let { JsonObject(it.filterKeys { key -> key !in setOf("body", "prompt") }) })
            "secret_base" to "patch" -> {
                val entry = store.patchStoryBody(text("id"), number("expected_revision"), text("old_text"), text("new_text"))
                put("story", json.encodeToJsonElement(entry).jsonObject.let { JsonObject(it.filterKeys { key -> key !in setOf("body", "prompt") }) }); put("replacements", 1)
            }
            "secret_base" to "delete" -> { store.deleteStory(text("id"), number("expected_revision")); put("deleted", true) }
            "shared_space" to "list" -> {
                val entries = store.snapshot().posts.sortedByDescending { it.createdAt }; val offset = number("offset", 0)
                put("total", entries.size); put("posts", buildJsonArray { entries.drop(offset).take(10).forEach { p -> add(buildJsonObject {
                    put("id", p.id); put("actor", p.actor); put("preview", p.text.take(400)); put("image_ids", json.encodeToJsonElement(p.imageIds)); put("likes", json.encodeToJsonElement(p.likes)); put("comment_count", p.comments.size); put("created_at", p.createdAt)
                }) } })
                put("next_offset", (offset + 10).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "shared_space" to "read" -> {
                val post = store.snapshot().posts.firstOrNull { it.id == text("id") } ?: error("space_not_found")
                val content = json.encodeToString(post); val offset = number("offset", 0)
                require(offset <= content.length) { "space_position_invalid" }; val end = spacePageEnd(content, offset)
                put("id", post.id); put("content_json_fragment", content.substring(offset, end)); put("image_ids", json.encodeToJsonElement(post.imageIds)); put("next_offset", end.takeIf { it < content.length }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "shared_space" to "publish" -> {
                val ids = if ("image_ids" in args) (args["image_ids"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid") } ?: error("space_arguments_invalid") else emptyList()
                val item = store.publishPost("ai", text("text", ""), ids); put("id", item.id); put("saved", true)
            }
            "shared_space" to "like" -> {
                val liked = (args["liked"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("space_arguments_invalid")
                put("likes", json.encodeToJsonElement(store.likePost(text("id"), "ai", liked).likes))
            }
            "shared_space" to "comment" -> put("comment", json.encodeToJsonElement(store.commentPost(text("id"), "ai", text("text"), args["reply_to"]?.let { text("reply_to") })))
            "shared_space" to "delete" -> { store.deletePost(text("id"), "ai"); put("deleted", true) }
            "photo_wall" to "list" -> {
                val entries = store.snapshot().photos; val offset = number("offset", 0)
                put("total", entries.size); put("photos", buildJsonArray { entries.drop(offset).take(30).forEachIndexed { i, p -> add(buildJsonObject { put("id", p.id); put("image_id", p.mediaId); put("note", p.note.take(400)); put("note_truncated", p.note.length > 400); put("revision", p.revision); put("position", offset + i) }) } })
                put("next_offset", (offset + 30).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "photo_wall" to "read" -> {
                require(("id" in args) xor ("image_id" in args)) { "space_arguments_invalid" }
                val state = store.snapshot()
                val mediaId = if ("id" in args) state.photos.firstOrNull { it.id == text("id") }?.mediaId ?: error("space_not_found") else text("image_id")
                require(state.photos.any { it.mediaId == mediaId } || state.posts.any { mediaId in it.imageIds }) { "space_not_found" }
                val (mime, bytes) = store.imageBytes(mediaId)
                image = UIMessagePart.Image(url = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}")
                put("image_id", mediaId); put("note", state.photos.firstOrNull { it.mediaId == mediaId }?.note.orEmpty())
            }
            "photo_wall" to "note" -> put("photo", json.encodeToJsonElement(store.setPhotoNote(text("id"), text("text"), number("expected_revision"))))
            "photo_wall" to "move" -> { store.movePhoto(text("id"), number("position")); put("saved", true) }
            "photo_wall" to "delete" -> { store.deletePhoto(text("id")); put("deleted", true) }
        }
    }
    return listOfNotNull(UIMessagePart.Text(result.toString()), image)
}

private fun spacePageEnd(content: String, offset: Int): Int {
    var end = minOf(content.length.toLong(), offset.toLong() + 12_000).toInt()
    if (end in 1 until content.length && Character.isHighSurrogate(content[end - 1]) && Character.isLowSurrogate(content[end])) end--
    return end
}
