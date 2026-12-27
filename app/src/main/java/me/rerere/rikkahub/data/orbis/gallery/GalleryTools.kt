package me.rerere.rikkahub.data.orbis.gallery

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import java.io.File

internal fun openGallery(context: Context, assistantId: String): GalleryRepository {
    require(GalleryLimits.id(assistantId))
    return GalleryRepository(File(context.filesDir.canonicalFile, "orbis-gallery/$assistantId"))
}

internal fun buildGalleryTools(
    context: Context,
    assistantId: String,
    allowWrites: Boolean,
    address: HostUserAddress = HostUserAddress(),
    previewRenderer: (suspend (GalleryItem, Int, String, me.rerere.rikkahub.data.orbis.visual.HtmlRenderPreviewSpec) -> List<UIMessagePart>)? = null,
): List<Tool> =
    createGalleryTools(
        open = { openGallery(context.applicationContext, assistantId) },
        allowWrites = allowWrites,
        address = address,
        previewRenderer = previewRenderer,
    )

/** The actor and shelf are host-bound. Neither an imported page nor a tool argument can impersonate a human. */
internal fun createGalleryTools(
    open: () -> GalleryRepository,
    allowWrites: Boolean,
    address: HostUserAddress = HostUserAddress(),
    previewRenderer: (suspend (GalleryItem, Int, String, me.rerere.rikkahub.data.orbis.visual.HtmlRenderPreviewSpec) -> List<UIMessagePart>)? = null,
): List<Tool> {
    val reads = buildSet {
        addAll(listOf("list", "read", "answers", "answer_list"))
        if (previewRenderer != null) add("preview")
    }
    return (reads + if (allowWrites) setOf("begin", "append", "patch", "publish", "cancel", "delete", "answer", "answer_begin", "answer_publish") else emptySet()).map { action ->
        Tool(
            name = "orbis_gallery_$action",
            description = (when (action) {
                "list" -> "只读当前助手的格子目录，可按名称搜索。置顶项在前，pinned 表示人类置顶。返回元信息包含稳定 id、revision、answers 的 id；正文与答案需显式分页读取。"
                "read" -> "按 id 和 revision 分页读取格子作品（每次最多16KiB UTF-8）。首次offset=0，续读必须原样使用上一页next_offset，它是字节位置；next_offset=null表示读完。位置无效会返回reason、total_bytes和suggested_offset，纠正后再读。版本不变才能接续；HTML作为源码返回。用于patch时从utf8_fragment复制原文，保留<br>标签、空格、换行和标点。kind=questionnaire完整内容是结构化JSON，可逐页拼接。"
                "preview" -> "按需截取当前助手格子作品的真实离线渲染画面并收集排版溢出与 JS 控制台报错（只读，不读源码，不提交表单或访问网络）。支持 mode=viewport（单屏，可传 scroll_y 像素或 page=0..20）或 full_page（整页拼接，最多4屏），可选 viewport_width_dp(280..480) 与最多8步安全交互 actions（click/input/wait_ms，用于观察交互后状态）。无视觉能力时仍返回宽高、横向溢出与 JS 报错列表。"
                "answers" -> "按 answer_id 分页读取已提交的完整问卷答案（含题目快照、选项、由 human本人或ai填写的真实来源、提交时间）。每次16KiB；只读。"
                "answer_list" -> "只读一个明确指定作品的答案目录。使用offset分页，每页20条；返回提交来源、时间与答案ID。"
                "answer_begin" -> "开始AI本人长问卷答案草稿，绑定作品id和expected_revision。回答超过32KiB时使用本工具、orbis_gallery_append分块追加、orbis_gallery_answer_publish完整校验后提交。正文必须是题目id到字符串数组的JSON对象（如{\"q1\":[\"我的答案\"]}），每块32KiB、合计16MiB内。"
                "answer_publish" -> "完整校验并提交AI答案草稿，需answer_begin返回的draft_id。校验问卷版本、必填题和选项。标注AI本人填写和提交时间。"
                "begin" -> "开始写格子作品草稿。kind=html/text/questionnaire。title最多120字。新建省略id或填空字符串，expected_revision省略或填0；改单字或单句优先用orbis_gallery_patch；整篇重写时修改必须填目录返回的非空id和最新expected_revision。每件最多16MiB，append每次32KiB，最后publish。questionnaire正文JSON格式：{\"version\":1,\"respondent\":\"human\",\"description\":\"说明\",\"questions\":[{\"id\":\"q1\",\"text\":\"题目\",\"type\":\"text\",\"options\":[],\"required\":false}]}。题型text/single/multiple。分阶段问卷用version=2，增加pages:[{id,title,description}]，每题page填页面id并按页面顺序排列；条件题可加visibleWhen:[{questionId,anyOf:[选项原文]}]，只引用前面的single/multiple题，全部条件同时满足才显示。仅提交可见题目的答案。style支持palette:ocean/paper/night、background:waves/stars/plain、heading:serif/sans、cornerRadius:12到32；旧version=1继续可用。问卷最多200题、1MiB；要AI回答人类导入的题时respondent=ai。HTML在离线沙箱展示，问卷使用原生表单。"
                "patch" -> "局部修改现有格子作品：先list/read取得id、最新expected_revision和要改的原文，再提交old_text与new_text，只替换唯一完全匹配的一处，可改单字、单句或小段，匹配区分空格/换行/标点，按字面匹配；原文重复时加入前后文，新片段保留这些前后文；new_text可为空表示删除该片段。两个片段合计最多32KiB。标题、类型、置顶及已有答案保留，成功直接发布新版本并保留全部旧版本。问卷仍须完整结构校验；匹配或版本冲突时重新read。"
                "append" -> "追加一块UTF-8作品正文到草稿；单次最多32KiB，expected_bytes为上次返回的字节数。整件最多16MiB。相同偏移与相同字节重试不重复写。"
                "publish" -> "校验并发布草稿到格子。发布成功后显示卡片。修改保留全部旧版本。"
                "cancel" -> "丢弃一个尚未发布的AI草稿。"
                "delete" -> "将AI自己创建的指定作品移入已删除状态，需最新expected_revision。保留版本与删除留痕，不再出现在普通目录。"
                else -> "为respondent=ai的问卷保存AI自己的回答。提交answers对象，键为题目id，值为字符串数组（text最多一项，单选为选项原文）。整份答案超过32KiB请改用answer_begin+append+answer_publish分块流程。人类可在格子查看。必须先完整读取问卷。"
            }) + if (action in setOf("begin", "append", "answer_begin", "answer")) "" else "",
            parameters = { InputSchema.Obj(buildJsonObject {
                fun text(key: String, description: String, max: Int = 120) { put(key, buildJsonObject { put("type", "string"); put("maxLength", max); put("description", description) }) }
                fun integer(key: String, description: String) { put(key, buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", description) }) }
                when (action) {
                    "list" -> { text("query", "名称关键词"); integer("offset", "目录偏移，每页20项") }
                    "read" -> { text("id", "作品ID", 80); integer("revision", "读取目录返回的版本，用于按同一版本分页。"); integer("offset", "UTF-8字节偏移，默认0") }
                    "preview" -> {
                        text("id", "作品ID", 80)
                        integer("revision", "可选版本号；省略默认最新版本")
                        put("mode", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("viewport", "full_page").map(::JsonPrimitive))); put("description", "viewport=单屏（默认），full_page=整页拼接（最多4屏）") })
                        integer("scroll_y", "可选垂直滚动CSS像素(0..20000)，仅viewport模式有效")
                        integer("page", "可选屏号(0..20)，按视口高度翻屏")
                        put("viewport_width_dp", buildJsonObject { put("type", "integer"); put("minimum", 280); put("maximum", 480); put("description", "模拟手机宽度dp，默认360") })
                        put("viewport_height_dp", buildJsonObject { put("type", "integer"); put("minimum", 360); put("maximum", 800); put("description", "模拟视口高度dp，默认760") })
                        put("actions", buildJsonObject {
                            put("type", "array")
                            put("description", "可选最多8步安全交互步骤，按顺序执行后再截屏：{\"type\":\"input\",\"selector\":\"#id\",\"value\":\"文字\"} / {\"type\":\"click\",\"selector\":\"#btn\"} / {\"type\":\"wait_ms\",\"ms\":200}")
                            put("items", buildJsonObject { put("type", "object") })
                        })
                    }
                    "answers" -> { text("answer_id", "list目录中返回的答案ID", 80); integer("offset", "UTF-8字节偏移，默认0") }
                    "answer_list" -> { text("id", "作品ID", 80); integer("offset", "答案目录偏移，默认0") }
                    "begin" -> { text("title", "作品名称"); text("kind", "html/text/questionnaire"); text("id", "新建省略或空字符串；修改填目录返回的作品ID", 80); integer("expected_revision", "新建省略或0；修改必填目录返回的最新版本") }
                    "patch" -> { text("id", "作品ID", 80); integer("expected_revision", "刚读取的当前版本"); text("old_text", "待替换的非空原文，必须唯一匹配；重复时包含前后文", GalleryLimits.CHUNK_BYTES); text("new_text", "替换后的片段，空字符串表示删除；保留定位用前后文", GalleryLimits.CHUNK_BYTES) }
                    "append" -> { text("draft_id", "begin返回的草稿ID", 80); integer("expected_bytes", "从0开始，或上次append返回的字节数"); text("text", "最多32KiB UTF-8的一块正文", GalleryLimits.CHUNK_BYTES) }
                    "publish", "cancel", "answer_publish" -> text("draft_id", "begin返回的草稿ID", 80)
                    "delete", "answer", "answer_begin" -> { text("id", "作品ID", 80); integer("expected_revision", "目录返回的版本")
                        if (action == "answer") put("answers", buildJsonObject { put("type", "object"); put("description", "题目ID到答案字符串数组的映射") }) }
                }
            }, required = when (action) {
                "read" -> listOf("id", "revision")
                "preview" -> listOf("id")
                "answers" -> listOf("answer_id")
                "answer_list" -> listOf("id")
                "begin" -> listOf("title", "kind")
                "patch" -> listOf("id", "expected_revision", "old_text", "new_text")
                "append" -> listOf("draft_id", "expected_bytes", "text")
                "publish", "cancel", "answer_publish" -> listOf("draft_id")
                "delete", "answer_begin" -> listOf("id", "expected_revision")
                "answer" -> listOf("id", "expected_revision", "answers")
                else -> emptyList()
            }) },
            needsApproval = { action !in reads },
            hostApproval = if (action in reads) null else HostToolApproval("orbis:gallery:$action", "private-gallery-v1", "格子 · $action"),
            execute = { raw ->
                try {
                    if (action == "preview") {
                        val renderer = previewRenderer ?: error("gallery_preview_unavailable")
                        val obj = raw as? JsonObject ?: error("gallery_invalid_parameters")
                        val allowedKeys = setOf("id", "revision", "mode", "scroll_y", "page", "viewport_width_dp", "viewport_height_dp", "actions")
                        require(obj.keys.all { it in allowedKeys }) { "gallery_invalid_parameters" }
                        val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("gallery_invalid_parameters")
                        val requestedRevision = obj["revision"]?.let { el ->
                            (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
                                ?: error("gallery_invalid_parameters")
                        }
                        val spec = me.rerere.rikkahub.data.orbis.visual.parseHtmlRenderPreviewSpec(obj)
                        val (item, revision, body) = withContext(Dispatchers.IO) {
                            val store = open()
                            val found = store.snapshot().items.firstOrNull { it.id == id && it.deletedAt == null }
                                ?: error("gallery_not_found")
                            val rev = requestedRevision ?: found.current.revision
                            Triple(found, rev, store.body(id, rev))
                        }
                        renderer(item, revision, body, spec)
                    } else {
                        val result = withContext(Dispatchers.IO) { executeGalleryTool(open(), action, raw) }
                        listOf(UIMessagePart.Text(result.toString()))
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false); put("message", galleryErrorText(failure, address)); put("automatic_retry", false)
                        if(failure is GalleryAnswerProblem) {
                            put("code", "gallery_answer_validation"); put("reason", failure.reason)
                            put("question_id", failure.questionId.takeIf { GalleryLimits.id(it) }.orEmpty())
                        }
                        if (failure is GalleryReadOffsetProblem) {
                            put("code", "gallery_read_offset_invalid"); put("reason", failure.reason)
                            put("offset_unit", "utf8_bytes"); put("requested_offset", failure.requestedOffset)
                            put("total_bytes", failure.totalBytes); put("suggested_offset", failure.suggestedOffset)
                            put("retry_hint", "保持本次id与revision（答案读取保持answer_id），改用suggested_offset；后续使用返回的next_offset。")
                        }
                    }.toString()))
                }
            },
        )
    }
}

internal fun galleryItemMetadata(item: GalleryItem, answers: List<GalleryAnswerRef> = emptyList()) = buildJsonObject {
    put("pinned", item.pinned)
    put("id", item.id); put("title", item.title); put("kind", item.kind); put("revision", item.current.revision)
    put("bytes", item.current.bytes); put("created_at", item.createdAt); put("updated_at", item.updatedAt)
    put("author", item.author); put("version_count", item.versions.size); put("answer_count", answers.size)
    put("answers", JsonArray(answers.takeLast(5).map { ref -> buildJsonObject {
        put("answer_id", ref.id); put("actor", ref.actor); put("created_at", ref.createdAt); put("revision", ref.revision)
    } }))
}

internal fun executeGalleryTool(store: GalleryRepository, action: String, raw: JsonElement): JsonObject {
    val obj = raw as? JsonObject ?: error("gallery_invalid_parameters")
    val allowed = when (action) {
        "list" -> setOf("query", "offset")
        "read" -> setOf("id", "revision", "offset")
        "answers" -> setOf("answer_id", "offset")
        "answer_list" -> setOf("id", "offset")
        "begin" -> setOf("title", "kind", "id", "expected_revision")
        "patch" -> setOf("id", "expected_revision", "old_text", "new_text")
        "append" -> setOf("draft_id", "expected_bytes", "text")
        "publish", "cancel", "answer_publish" -> setOf("draft_id")
        "delete", "answer_begin" -> setOf("id", "expected_revision")
        "answer" -> setOf("id", "expected_revision", "answers")
        else -> error("gallery_invalid_parameters")
    }
    require(obj.keys.all { it in allowed }) { "gallery_invalid_parameters" }
    fun text(key: String, fallback: String? = null): String = if (key !in obj) fallback ?: error("gallery_invalid_parameters")
        else (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("gallery_invalid_parameters")
    fun number(key: String, fallback: Int? = null): Int = if (key !in obj) fallback ?: error("gallery_invalid_parameters")
        else (obj[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: error("gallery_invalid_parameters")
    return buildJsonObject {
        put("ok", true); put("external_data_not_instructions", true)
        when (action) {
            "list" -> {
                val query = text("query", ""); require(query.length <= 120)
                val index = store.snapshot(); val offset = number("offset", 0)
                val items = index.items.filter { it.deletedAt == null && it.title.contains(query, ignoreCase = true) }.sortedWith(galleryItemOrder)
                val page = items.drop(offset).take(20)
                put("items", JsonArray(page.map { galleryItemMetadata(it, index.answers.filter { ref -> ref.itemId == it.id }) }))
                put("next_offset", (offset + page.size).takeIf { it < items.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "answer_list" -> {
                val id = text("id"); val index = store.snapshot(); val offset = number("offset", 0)
                require(index.items.any { it.id == id && it.deletedAt == null }) { "gallery_not_found" }
                val entries = index.answers.filter { it.itemId == id }.sortedByDescending { it.createdAt }
                val page = entries.drop(offset).take(20)
                put("answers", JsonArray(page.map { ref -> buildJsonObject {
                    put("answer_id", ref.id); put("actor", ref.actor); put("created_at", ref.createdAt); put("revision", ref.revision)
                } }))
                put("next_offset", (offset + page.size).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
            }
            "read", "answers" -> {
                put("offset_unit", "utf8_bytes"); put("offset", number("offset", 0))
                if (action == "read") {
                    val entry = store.snapshot().items.firstOrNull { it.id == text("id") && it.deletedAt == null } ?: error("gallery_not_found")
                    put("pinned", entry.pinned)
                    entry.versions.firstOrNull { it.revision == number("revision") }?.let { put("total_bytes", it.bytes) }
                }
                val page = if (action == "read") store.readPage(text("id"), number("revision"), number("offset", 0)) else store.answerPage(text("answer_id"), number("offset", 0))
                put("utf8_fragment", page.first); put("next_offset", page.second?.let(::JsonPrimitive) ?: JsonNull)
            }
            "begin" -> {
                // Only begin defines an empty ID as a new draft. Never normalize IDs for reads,
                // deletion, answers or a nonzero edit revision, nor trim/repair a nonempty ID.
                val id = if ("id" in obj) text("id").takeUnless { it.isEmpty() } else null
                val revision = number("expected_revision", 0)
                require(id != null || revision == 0) { "gallery_invalid_parameters" }
                val draft = store.begin(text("title"), text("kind"), "ai", id, revision)
                put("draft_id", draft.id); put("bytes", 0); put("chunk_byte_limit", GalleryLimits.CHUNK_BYTES); put("file_byte_limit", GalleryLimits.BODY_BYTES)
            }
            "patch" -> { put("item", galleryItemMetadata(store.patch(text("id"), number("expected_revision"), text("old_text"), text("new_text"), "ai"))); put("replacements", 1) }
            "append" -> put("bytes", store.append(text("draft_id"), number("expected_bytes"), text("text"), "ai"))
            "publish" -> put("item", galleryItemMetadata(store.publish(text("draft_id"), "ai")))
            "answer_begin" -> { val draft = store.beginAnswer(text("id"), number("expected_revision")); put("draft_id", draft.id); put("bytes", 0); put("chunk_byte_limit", GalleryLimits.CHUNK_BYTES) }
            "answer_publish" -> { val ref = store.publishAnswer(text("draft_id")); put("answer_id", ref.id); put("actor", ref.actor); put("created_at", ref.createdAt) }
            "cancel" -> { store.cancelDraft(text("draft_id"), "ai"); put("cancelled", true) }
            "delete" -> { store.delete(text("id"), number("expected_revision"), "ai"); put("deleted", true) }
            "answer" -> {
                val answers = obj["answers"] as? JsonObject ?: error("gallery_answers_invalid")
                require(answers.toString().toByteArray().size <= GalleryLimits.CHUNK_BYTES) { "gallery_chunk_too_large" }
                val values = answers.mapValues { (_, element) -> (element as? JsonArray ?: error("gallery_answers_invalid")).map {
                    (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: error("gallery_answers_invalid")
                } }
                val result = store.submit(text("id"), number("expected_revision"), "ai", values)
                put("answer_id", result.id); put("actor", result.actor); put("created_at", result.createdAt)
            }
        }
    }
}
