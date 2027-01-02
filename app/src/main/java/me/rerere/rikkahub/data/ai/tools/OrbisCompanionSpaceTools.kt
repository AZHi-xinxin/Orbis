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
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.spaces.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

private const val SECRET_BASE_LIST_DEFAULT_LIMIT = 20
private const val SECRET_BASE_LIST_MAX_LIMIT = 50
private val SECRET_BASE_QUERY_SPLIT_REGEX = Regex("""\s+""")
private val SECRET_BASE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun parseSecretBaseDateBound(raw: String, endOfDay: Boolean): Long {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "space_date_filter_invalid" }
    trimmed.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
    val zone = ZoneId.systemDefault()
    runCatching { LocalDate.parse(trimmed) }.getOrNull()?.let { d ->
        return if (endOfDay) {
            d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        } else {
            d.atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }
    runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
    runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
    runCatching { LocalDateTime.parse(trimmed).atZone(zone).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
    throw IllegalArgumentException("space_date_filter_invalid")
}

private fun formatSecretBaseTimestamp(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(SECRET_BASE_TIME_FMT)

internal fun createOrbisCompanionSpaceTools(
    context: Context,
    assistantId: String,
    chatImages: PhotoWallChatImages? = null,
    chatVideos: PhotoWallChatVideos? = null,
    address: HostUserAddress = HostUserAddress(),
    encounterPhotos: PhotoWallEncounterPhotos? = null,
): List<Tool> =
    createOrbisCompanionSpaceTools(
        encounterPhotos = encounterPhotos,
        chatImages = chatImages,
        chatVideos = chatVideos,
        address = address,
        loadStickerImage = { stickerId ->
            val repo = OrbisStickers.open(context.applicationContext)
            val file = repo.fileForId(stickerId) ?: return@createOrbisCompanionSpaceTools null
            if (!file.isFile || file.length() !in 1..CompanionSpaceLimits.MEDIA_BYTES.toLong()) return@createOrbisCompanionSpaceTools null
            normalizeCompanionSpaceImage(file.readBytes())
        },
    ) { OrbisCompanionSpacesStore.open(context, assistantId) }

/** Trusted assistant identity and actor stay outside the model arguments. All read content is data. */
internal fun createOrbisCompanionSpaceTools(
    chatImages: PhotoWallChatImages? = null,
    chatVideos: PhotoWallChatVideos? = null,
    address: HostUserAddress = HostUserAddress(),
    loadStickerImage: (suspend (String) -> ByteArray?)? = null,
    encounterPhotos: PhotoWallEncounterPhotos? = null,
    open: () -> OrbisCompanionSpacesStore,
): List<Tool> = listOf(
    spaceTool("secret_base", "秘密基地：list 支持按 query（关键词搜标题/原指令/正文）、has_body（true已有正文/false待创作）、sort（default置顶优先+更新倒序 / created_desc / created_asc / updated_desc / updated_asc）、limit（1–50默认20）、created_after/created_before/updated_after/updated_before（YYYY-MM-DD或ISO时间）本地筛选后分页，列出番外标题/版本/时间/total_length（read 全文总字符数，便于直接算尾段 offset）与 body_length，pinned 表示人类置顶；read 按 id 分页读取人类原指令与正文（offset 字符偏移，每页12000，同时返回 total_length/body_length）；续写优先用 append，传 id、expected_revision、text 直接往正文末尾原样追加（如需分段请自带换行）；改单字/单句用 patch，传 id、expected_revision、old_text、new_text，只替换正文中唯一完全匹配的一处，直接保存；区分标点/空格/换行，重复时原文和新文都带上定位用的前后文；new_text可为空表示删除该片段，两个片段合计最多32KiB。匹配或版本冲突时先重读。write 用于整篇写入番外正文 text，须 id+expected_revision；delete 删除番外须 id+expected_revision。人类原指令只读，人类可见番外正文。", listOf("list", "read", "write", "patch", "append", "delete"), open, address = address),
    spaceTool("shared_space", "共同空间：仅当前助手与所属人类可见的本地私人朋友圈，用户说社区/公开朋友圈时应使用orbis_community。list 分页读动态概要/点赞数/评论数；read 指定 id 分页读完整动态及评论（offset默认0，接next_offset），附图用 photo_wall read 的 image_id；publish 发布 AI 自己的 text，可附 image_ids（当前照片墙/动态里已有图片ID，最多9张）；like 用 id+liked 点赞/取消；comment 用 id+text 评论，reply_to 可回复该动态中某条评论；delete 只能删除AI自己动态。", listOf("list", "read", "publish", "like", "comment", "delete"), open, address = address),
    spaceTool("photo_wall", "照片墙（支持多相册分类、照片与短视频收藏）：album_list 列出全部分类相册及默认主相册张数；album_create(name,description?,wall_style?,tone?) 新建相册；album_update(album_id,name?,description?,cover_media_id?,wall_style?,pinned?) 编辑相册；album_delete(album_id) 删除相册并将内容安全移回主相册；move_to_album(id,album_id?) 移动照片/短视频归类。encounter_photos 列出当前对话《相遇》蓝席照片的 image_code、名称，save_encounter(image_code,album_id?,text?) 收藏一张并返回照片编号及是否已收藏。chat_images 分页列出当前对话图片码；read_chat 看原图；save_chat(image_code,text?,album_id?) 收藏聊天图；chat_videos 分页列出当前对话短视频码并查询是否已授权 AI 存入；save_video(video_code,text?,album_id?) 收藏短视频（≤90秒/32MB，须人类先在照片墙开启「允许 AI 存入短视频」且经审批）；save_sticker(sticker_id,text?,album_id?) 从本机表情包库转存进相册。list(offset?,album_id?) 分页列出照片与短视频（含 media_type、duration_ms）；read 用 id 或 image_id 读取真实图片（短视频返回封面帧）；note 改背面备注；move 调顺序；delete 删除。", listOf("list", "read", "chat_images", "read_chat", "save_chat", "encounter_photos", "save_encounter", "chat_videos", "save_video", "save_sticker", "album_list", "album_create", "album_update", "album_delete", "move_to_album", "note", "move", "delete"), open, chatImages, chatVideos, loadStickerImage, address, encounterPhotos),
)

private fun spaceTool(
    module: String,
    instructions: String,
    actions: List<String>,
    open: () -> OrbisCompanionSpacesStore,
    chatImages: PhotoWallChatImages? = null,
    chatVideos: PhotoWallChatVideos? = null,
    loadStickerImage: (suspend (String) -> ByteArray?)? = null,
    address: HostUserAddress = HostUserAddress(),
    encounterPhotos: PhotoWallEncounterPhotos? = null,
) = Tool(
    name = "orbis_$module", description = instructions + " 每次只填当前 action 使用的字段。目录读取示例：{\"action\":\"list\",\"offset\":0}。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(actions.map(::JsonPrimitive))) })
        listOf("id", "image_id", "reply_to").forEach { put(it, buildJsonObject { put("type", "string") }) }
        if (module == "photo_wall") {
            put("image_code", buildJsonObject { put("type", "string"); put("description", "chat_images 或 encounter_photos 返回的图片码") })
            put("video_code", buildJsonObject { put("type", "string"); put("description", "chat_videos 返回的短视频码") })
            put("sticker_id", buildJsonObject { put("type", "string"); put("description", "orbis_stickers 返回的本机表情包编号") })
            put("album_id", buildJsonObject { put("type", "string"); put("description", "相册 ID（list 时传 default 仅看默认未分类，move_to_album 留空移回默认）") })
            put("name", buildJsonObject { put("type", "string"); put("maxLength", 60); put("description", "相册名称") })
            put("description", buildJsonObject { put("type", "string"); put("maxLength", 300); put("description", "相册简介") })
            put("cover_media_id", buildJsonObject { put("type", "string"); put("description", "相册封面图片 image_id") })
            put("wall_style", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("polaroid", "album", "hanging", "collage").map(::JsonPrimitive))) })
            put("tone", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("linen", "sage", "rose", "slate", "sand", "charcoal").map(::JsonPrimitive))) })
            put("pinned", buildJsonObject { put("type", "boolean") })
        }
        if (module == "secret_base") {
            put("query", buildJsonObject { put("type", "string"); put("maxLength", 80); put("description", "仅 list：按关键词本地检索标题、人类原指令或正文，列表仍只返回轻量元数据") })
            put("has_body", buildJsonObject { put("type", "boolean"); put("description", "仅 list：true 只看已有正文，false 只看尚未写正文的待创作番外") })
            put("sort", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(listOf("default", "created_desc", "created_asc", "updated_desc", "updated_asc").map(::JsonPrimitive)))
                put("description", "仅 list：排序方式，default 为置顶优先+更新时间倒序")
            })
            put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", SECRET_BASE_LIST_MAX_LIMIT); put("description", "仅 list：每页返回条数（1–50，默认20）") })
            listOf("created_after", "created_before", "updated_after", "updated_before").forEach { key ->
                put(key, buildJsonObject { put("type", "string"); put("maxLength", 40); put("description", "仅 list：可选时间范围筛选（YYYY-MM-DD 或 ISO-8601）") })
            }
            listOf("old_text", "new_text").forEach { key -> put(key, buildJsonObject { put("type", "string"); put("maxLength", 32768); put("description", if (key == "old_text") "patch待替换的非空正文原文，必须唯一匹配" else "patch替换后的片段；空字符串表示删除，保留定位前后文") }) }
        }
        put("text", buildJsonObject { put("type", "string"); put("description", "正文或备注，原样保存") })
        listOf("offset", "expected_revision", "position").forEach { put(it, buildJsonObject { put("type", "integer"); put("minimum", 0) }) }
        put("liked", buildJsonObject { put("type", "boolean") })
        put("image_ids", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("maxItems", 9) })
    }, required = listOf("action")) },
    needsApproval = { raw -> ((raw as? JsonObject)?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content !in setOf("list", "read", "chat_images", "read_chat", "encounter_photos", "chat_videos", "album_list") },
    hostApproval = HostToolApproval("orbis:spaces:$module", "companion-spaces-v1", "共同空间 · $module"),
    execute = { raw ->
        try { withContext(Dispatchers.IO) {
            val args = raw as? JsonObject
            val action = (args?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (module == "photo_wall" && action in setOf("encounter_photos", "save_encounter")) {
                (encounterPhotos ?: error("space_encounter_seat")).execute(open(), requireNotNull(args))
            } else if (module == "photo_wall" && action in setOf("chat_images", "read_chat", "save_chat")) {
                (chatImages ?: error("space_chat_unavailable")).execute(open(), requireNotNull(args))
            } else if (module == "photo_wall" && action in setOf("chat_videos", "save_video")) {
                (chatVideos ?: error("space_chat_unavailable")).execute(open(), requireNotNull(args))
            } else if (module == "photo_wall" && action == "save_sticker") {
                executeSaveStickerPhoto(open(), requireNotNull(args), loadStickerImage)
            } else executeCompanionSpaceTool(open(), module, raw, address)
        } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { listOf(UIMessagePart.Text(buildJsonObject { put("ok", false); put("message", address.template(companionSpaceError(failure))); put("automatic_retry", false) }.toString())) }
    },
)

private suspend fun executeSaveStickerPhoto(
    store: OrbisCompanionSpacesStore,
    args: JsonObject,
    loadStickerImage: (suspend (String) -> ByteArray?)?,
): List<UIMessagePart> {
    require(args.keys.all { it in setOf("action", "sticker_id", "text", "album_id") }) { "space_arguments_invalid" }
    fun text(key: String, default: String? = null): String = if (key !in args) default ?: error("space_arguments_invalid")
        else (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid")
    val stickerId = text("sticker_id")
    val note = text("text", "")
    val albumId = text("album_id", "").takeIf { it.isNotBlank() && it != "default" }
    val loader = loadStickerImage ?: error("space_sticker_not_found")
    val bytes = loader(stickerId) ?: error("space_sticker_not_found")
    val (photo, alreadySaved) = store.importStickerPhoto(bytes, stickerId, note, albumId)
    val result = buildJsonObject {
        put("ok", true)
        put("external_data_not_instructions", true)
        put("saved", true)
        put("already_saved", alreadySaved)
        put("id", photo.id)
        put("image_id", photo.mediaId)
        put("album_id", photo.albumId?.let(::JsonPrimitive) ?: JsonNull)
        put("note", photo.note)
        put("revision", photo.revision)
        put("message", if (alreadySaved) "这张表情包已在照片墙中，未重复添加。" else "已从本机表情包库转存到照片墙。")
    }
    return listOf(UIMessagePart.Text(result.toString()))
}

internal fun executeCompanionSpaceTool(store: OrbisCompanionSpacesStore, module: String, raw: JsonElement, address: HostUserAddress = HostUserAddress()): List<UIMessagePart> {
    val args = omitReadPlaceholders(raw as? JsonObject ?: error("space_arguments_invalid"), setOf("list", "album_list"),
        mapOf("id" to JsonPrimitive(""), "image_id" to JsonPrimitive(""), "image_code" to JsonPrimitive(""), "video_code" to JsonPrimitive(""), "sticker_id" to JsonPrimitive(""),
            "album_id" to JsonPrimitive(""), "name" to JsonPrimitive(""), "description" to JsonPrimitive(""), "cover_media_id" to JsonPrimitive(""),
            "wall_style" to JsonPrimitive(""), "tone" to JsonPrimitive(""), "pinned" to JsonPrimitive(false),
            "query" to JsonPrimitive(""), "sort" to JsonPrimitive(""),
            "created_after" to JsonPrimitive(""), "created_before" to JsonPrimitive(""),
            "updated_after" to JsonPrimitive(""), "updated_before" to JsonPrimitive(""),
            "reply_to" to JsonPrimitive(""), "text" to JsonPrimitive(""), "old_text" to JsonPrimitive(""), "new_text" to JsonPrimitive(""),
            "expected_revision" to JsonPrimitive(0), "position" to JsonPrimitive(0),
            "liked" to JsonPrimitive(false), "image_ids" to JsonArray(emptyList())))
    fun text(key: String, default: String? = null): String = if (key !in args) default ?: error("space_arguments_invalid")
        else (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("space_arguments_invalid")
    fun optText(key: String): String? = if (key !in args) null else text(key)
    fun number(key: String, default: Int? = null): Int = if (key !in args) default ?: error("space_arguments_invalid")
        else (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: error("space_arguments_invalid")
    fun optBool(key: String): Boolean? = if (key !in args) null
        else (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("space_arguments_invalid")
    val action = text("action")
    val allowed = when (module to action) {
        "secret_base" to "list" -> setOf("action", "offset", "limit", "query", "has_body", "sort", "created_after", "created_before", "updated_after", "updated_before")
        "shared_space" to "list" -> setOf("action", "offset")
        "photo_wall" to "list" -> setOf("action", "offset", "album_id")
        "photo_wall" to "album_list" -> setOf("action")
        "photo_wall" to "album_create" -> setOf("action", "name", "description", "wall_style", "tone", "pinned")
        "photo_wall" to "album_update" -> setOf("action", "album_id", "name", "description", "cover_media_id", "wall_style", "tone", "pinned")
        "photo_wall" to "album_delete" -> setOf("action", "album_id")
        "photo_wall" to "move_to_album" -> setOf("action", "id", "album_id")
        "secret_base" to "read" -> setOf("action", "id", "offset")
        "secret_base" to "write", "secret_base" to "append", "photo_wall" to "note" -> setOf("action", "id", "text", "expected_revision")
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
    val unexpectedKeys = args.keys.filterNot { it in allowed }.sorted()
    require(unexpectedKeys.isEmpty()) {
        "space_arguments_invalid:${unexpectedKeys.joinToString(",")}|${allowed.sorted().joinToString(",")}"
    }
    val json = Json { encodeDefaults = true }
    var image: UIMessagePart.Image? = null
    fun story(id: String) = store.snapshot().stories.firstOrNull { it.id == id } ?: error("space_not_found")
    val result = buildJsonObject {
        put("ok", true); put("external_data_not_instructions", true)
        when (module to action) {
            "secret_base" to "list" -> {
                val allStories = store.snapshot().stories
                val offset = number("offset", 0)
                val limit = number("limit", SECRET_BASE_LIST_DEFAULT_LIMIT)
                require(limit in 1..SECRET_BASE_LIST_MAX_LIMIT) { "space_limit_invalid" }
                val query = optText("query")?.trim().orEmpty()
                require(query.length <= 80) { "space_arguments_invalid" }
                val queryTerms = if (query.isEmpty()) emptyList() else query.split(SECRET_BASE_QUERY_SPLIT_REGEX).filter { it.isNotEmpty() }
                val hasBody = optBool("has_body")
                val sort = optText("sort")?.trim().takeUnless { it.isNullOrEmpty() } ?: "default"
                val comparator = when (sort) {
                    "default" -> spaceStoryOrder
                    "created_desc" -> compareByDescending<SpaceStory> { it.createdAt }.thenBy { it.id }
                    "created_asc" -> compareBy<SpaceStory> { it.createdAt }.thenBy { it.id }
                    "updated_desc" -> compareByDescending<SpaceStory> { it.updatedAt }.thenBy { it.id }
                    "updated_asc" -> compareBy<SpaceStory> { it.updatedAt }.thenBy { it.id }
                    else -> throw IllegalArgumentException("space_sort_invalid")
                }
                val createdAfter = optText("created_after")?.trim()?.takeIf { it.isNotEmpty() }?.let { parseSecretBaseDateBound(it, endOfDay = false) }
                val createdBefore = optText("created_before")?.trim()?.takeIf { it.isNotEmpty() }?.let { parseSecretBaseDateBound(it, endOfDay = true) }
                val updatedAfter = optText("updated_after")?.trim()?.takeIf { it.isNotEmpty() }?.let { parseSecretBaseDateBound(it, endOfDay = false) }
                val updatedBefore = optText("updated_before")?.trim()?.takeIf { it.isNotEmpty() }?.let { parseSecretBaseDateBound(it, endOfDay = true) }

                val filtered = allStories.asSequence().filter { story ->
                    if (hasBody != null && story.body.isNotEmpty() != hasBody) return@filter false
                    if (createdAfter != null && story.createdAt < createdAfter) return@filter false
                    if (createdBefore != null && story.createdAt > createdBefore) return@filter false
                    if (updatedAfter != null && story.updatedAt < updatedAfter) return@filter false
                    if (updatedBefore != null && story.updatedAt > updatedBefore) return@filter false
                    if (queryTerms.isNotEmpty()) {
                        val allHit = queryTerms.all { term ->
                            story.title.contains(term, ignoreCase = true) ||
                                story.prompt.contains(term, ignoreCase = true) ||
                                story.body.contains(term, ignoreCase = true)
                        }
                        if (!allHit) return@filter false
                    }
                    true
                }.sortedWith(comparator).toList()

                val isFiltered = queryTerms.isNotEmpty() || hasBody != null ||
                    createdAfter != null || createdBefore != null || updatedAfter != null || updatedBefore != null
                put("total", filtered.size)
                if (isFiltered) put("total_all", allStories.size)
                put("limit", limit)
                put("sort", sort)
                put("items", buildJsonArray {
                    filtered.drop(offset).take(limit).forEach { story ->
                        add(buildJsonObject {
                            put("id", story.id)
                            put("title", story.title)
                            put("revision", story.revision)
                            put("pinned", story.pinned)
                            put("has_body", story.body.isNotEmpty())
                            put("total_length", secretBaseReadableContent(story, address).length)
                            put("body_length", story.body.length)
                            put("created_at", formatSecretBaseTimestamp(story.createdAt))
                            put("updated_at", formatSecretBaseTimestamp(story.updatedAt))
                            if (queryTerms.isNotEmpty()) {
                                val matchedFields = buildList {
                                    if (queryTerms.any { story.title.contains(it, ignoreCase = true) }) add("title")
                                    if (queryTerms.any { story.prompt.contains(it, ignoreCase = true) }) add("prompt")
                                    if (queryTerms.any { story.body.contains(it, ignoreCase = true) }) add("body")
                                }
                                put("matched_in", JsonArray(matchedFields.map(::JsonPrimitive)))
                            }
                        })
                    }
                })
                put("next_offset", (offset + limit).takeIf { it < filtered.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "secret_base" to "read" -> {
                val entry = story(text("id")); val offset = number("offset", 0)
                put("pinned", entry.pinned)
                val content = secretBaseReadableContent(entry, address)
                require(offset <= content.length) { "space_position_invalid" }
                val start = if (offset in 1 until content.length && Character.isHighSurrogate(content[offset - 1]) && Character.isLowSurrogate(content[offset])) offset - 1 else offset
                val end = spacePageEnd(content, start)
                put("id", entry.id); put("title", entry.title); put("revision", entry.revision)
                put("total_length", content.length); put("body_length", entry.body.length)
                put("content", content.substring(start, end)); put("next_offset", end.takeIf { it < content.length }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "secret_base" to "write" -> {
                val entry = store.writeStoryBody(text("id"), text("text"), number("expected_revision"))
                put("story", json.encodeToJsonElement(entry).jsonObject.let { JsonObject(it.filterKeys { key -> key !in setOf("body", "prompt") }) })
                put("body_length", entry.body.length)
                put("total_length", secretBaseReadableContent(entry, address).length)
            }
            "secret_base" to "patch" -> {
                val entry = store.patchStoryBody(text("id"), number("expected_revision"), text("old_text"), text("new_text"))
                put("story", json.encodeToJsonElement(entry).jsonObject.let { JsonObject(it.filterKeys { key -> key !in setOf("body", "prompt") }) }); put("replacements", 1)
                put("body_length", entry.body.length)
                put("total_length", secretBaseReadableContent(entry, address).length)
            }
            "secret_base" to "append" -> {
                val appendText = text("text")
                val entry = store.appendStoryBody(text("id"), number("expected_revision"), appendText)
                put("story", json.encodeToJsonElement(entry).jsonObject.let { JsonObject(it.filterKeys { key -> key !in setOf("body", "prompt") }) })
                put("appended_length", appendText.length)
                put("body_length", entry.body.length)
                put("total_length", secretBaseReadableContent(entry, address).length)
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
            "photo_wall" to "album_list" -> {
                val snap = store.snapshot()
                val counts = snap.photos.groupingBy { it.albumId }.eachCount()
                put("total_photos", snap.photos.size)
                put("default_album_photo_count", counts[null] ?: 0)
                put("albums", buildJsonArray {
                    snap.albums.sortedWith(spaceAlbumOrder).forEach { album ->
                        add(buildJsonObject {
                            put("album_id", album.id)
                            put("name", album.name)
                            put("description", album.description)
                            put("photo_count", counts[album.id] ?: 0)
                            put("cover_media_id", album.coverMediaId?.let(::JsonPrimitive) ?: JsonNull)
                            put("wall_style", album.wallStyle?.let(::JsonPrimitive) ?: JsonNull)
                            put("tone", album.tone)
                            put("pinned", album.pinned)
                        })
                    }
                })
            }
            "photo_wall" to "album_create" -> {
                val album = store.createAlbum(
                    name = text("name"),
                    description = text("description", ""),
                    tone = optText("tone") ?: "linen",
                    wallStyle = optText("wall_style")?.takeIf { it.isNotBlank() },
                    pinned = optBool("pinned") ?: false,
                )
                put("album_id", album.id); put("name", album.name); put("saved", true)
            }
            "photo_wall" to "album_update" -> {
                val album = store.updateAlbum(
                    id = text("album_id"),
                    name = optText("name"),
                    description = optText("description"),
                    coverMediaId = optText("cover_media_id")?.takeIf { it.isNotBlank() },
                    clearCover = optText("cover_media_id") == "",
                    wallStyle = optText("wall_style")?.takeIf { it.isNotBlank() },
                    clearWallStyle = optText("wall_style") == "",
                    tone = optText("tone"),
                    pinned = optBool("pinned"),
                )
                put("album_id", album.id); put("name", album.name); put("saved", true)
            }
            "photo_wall" to "album_delete" -> {
                store.deleteAlbum(text("album_id"), deletePhotos = false)
                put("deleted", true)
                put("photos_preserved_in_default_album", true)
            }
            "photo_wall" to "move_to_album" -> {
                val targetAlbum = optText("album_id")?.takeIf { it.isNotBlank() && it != "default" }
                val updated = store.setPhotoAlbum(text("id"), targetAlbum)
                put("id", updated.id)
                put("album_id", updated.albumId?.let(::JsonPrimitive) ?: JsonNull)
                put("saved", true)
            }
            "photo_wall" to "list" -> {
                val snap = store.snapshot()
                val filterAlbum = optText("album_id")?.takeIf { it.isNotBlank() }
                val entries = when (filterAlbum) {
                    null -> snap.photos
                    "default", "uncategorized" -> snap.photos.filter { it.albumId == null }
                    else -> {
                        require(snap.albums.any { it.id == filterAlbum }) { "space_album_not_found" }
                        snap.photos.filter { it.albumId == filterAlbum }
                    }
                }
                val offset = number("offset", 0)
                put("total", entries.size)
                put("album_count", snap.albums.size)
                put("video_count", entries.count { it.isVideo })
                put("allow_ai_video_save", snap.allowAiVideoSave)
                put("photos", buildJsonArray { entries.drop(offset).take(30).forEachIndexed { i, p -> add(buildJsonObject {
                    put("id", p.id); put("image_id", p.mediaId); put("note", p.note.take(400)); put("note_truncated", p.note.length > 400)
                    put("revision", p.revision); put("position", offset + i)
                    put("album_id", p.albumId?.let(::JsonPrimitive) ?: JsonNull)
                    put("media_type", if (p.isVideo) "video" else "photo")
                    p.videoDurationMs?.let { put("duration_ms", it) }
                }) } })
                put("next_offset", (offset + 30).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "photo_wall" to "read" -> {
                require(("id" in args) xor ("image_id" in args)) { "space_arguments_invalid" }
                val state = store.snapshot()
                val targetPhoto = if ("id" in args) state.photos.firstOrNull { it.id == text("id") } ?: error("space_not_found")
                else state.photos.firstOrNull { it.mediaId == text("image_id") }
                val mediaId = targetPhoto?.mediaId ?: text("image_id")
                require(state.photos.any { it.mediaId == mediaId } || state.posts.any { mediaId in it.imageIds }) { "space_not_found" }
                val (mime, bytes) = store.imageBytes(mediaId)
                image = UIMessagePart.Image(url = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}")
                put("image_id", mediaId); put("note", targetPhoto?.note.orEmpty())
                if (targetPhoto?.isVideo == true) {
                    put("media_type", "video")
                    targetPhoto.videoDurationMs?.let { put("duration_ms", it) }
                    put("message", "这是照片墙收藏的短视频，已返回封面帧画面供参考。")
                } else {
                    put("media_type", "photo")
                }
            }
            "photo_wall" to "note" -> put("photo", json.encodeToJsonElement(store.setPhotoNote(text("id"), text("text"), number("expected_revision"))))
            "photo_wall" to "move" -> { store.movePhoto(text("id"), number("position")); put("saved", true) }
            "photo_wall" to "delete" -> { store.deletePhoto(text("id")); put("deleted", true) }
        }
    }
    return listOfNotNull(UIMessagePart.Text(result.toString()), image)
}

private fun secretBaseReadableContent(entry: SpaceStory, address: HostUserAddress): String =
    address.template("原番外指令（人类填写，只读）：\n") + entry.prompt + "\n\n番外正文：\n" + entry.body

private fun spacePageEnd(content: String, offset: Int): Int {
    var end = minOf(content.length.toLong(), offset.toLong() + 12_000).toInt()
    if (end in 1 until content.length && Character.isHighSurrogate(content[end - 1]) && Character.isLowSurrogate(content[end])) end--
    return end
}
