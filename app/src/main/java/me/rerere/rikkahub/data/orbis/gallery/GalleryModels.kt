package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal val galleryJson = Json { encodeDefaults = true; ignoreUnknownKeys = false }

/** Bodies live in separate immutable files, never in the chat database or the catalogue. */
@Serializable internal data class GalleryVersion(val revision: Int, val bytes: Int, val sha256: String, val createdAt: Long, val actor: String)
@Serializable internal data class GalleryItem(
    val id: String, val title: String, val kind: String, val author: String, val createdAt: Long,
    val updatedAt: Long, val versions: List<GalleryVersion>, val deletedAt: Long? = null,
    val deletedBy: String? = null, val favorite: Boolean = false, val preview: String = "",
    val pinned: Boolean = false,
) { val current get() = versions.last() }

/** Shared by the native shelf and AI pagination; content dates stay unchanged by pinning. */
internal val galleryItemOrder = compareByDescending<GalleryItem> { it.pinned }
    .thenByDescending { it.updatedAt }.thenBy { it.id }

@Serializable internal data class GalleryAnswerRef(val id: String, val itemId: String, val revision: Int, val actor: String, val createdAt: Long)
@Serializable internal data class GalleryIndex(
    val version: Int = 1, val customName: String = "", val items: List<GalleryItem> = emptyList(),
    val answers: List<GalleryAnswerRef> = emptyList(),
)
@Serializable internal data class GalleryCondition(val questionId: String, val anyOf: List<String>)
@Serializable internal data class GalleryQuestion(val id: String, val text: String, val type: String = "text", val options: List<String> = emptyList(), val required: Boolean = false,
    val page: String = "", val visibleWhen: List<GalleryCondition> = emptyList())
@Serializable internal data class GalleryFormPage(val id: String, val title: String, val description: String = "")
@Serializable internal data class GalleryFormStyle(val palette: String = "ocean", val background: String = "waves", val heading: String = "serif", val cornerRadius: Int = 24)
@Serializable internal data class GalleryQuestionnaire(val version: Int = 1, val respondent: String = "human", val description: String = "", val questions: List<GalleryQuestion>,
    val pages: List<GalleryFormPage> = emptyList(), val style: GalleryFormStyle = GalleryFormStyle())
@Serializable internal data class GalleryAnswers(val ref: GalleryAnswerRef, val questions: List<GalleryQuestion>, val answers: Map<String, List<String>>)
@Serializable internal data class GalleryDraft(val id: String, val itemId: String, val title: String, val kind: String, val expectedRevision: Int, val actor: String, val createdAt: Long)

internal object GalleryLimits {
    const val BODY_BYTES = 16 * 1024 * 1024
    const val CHUNK_BYTES = 32 * 1024
    const val READ_BYTES = 16 * 1024
    const val INDEX_BYTES = 8 * 1024 * 1024
    const val QUESTIONNAIRE_BYTES = 1024 * 1024
    const val ITEMS = 2000
    const val VERSIONS = 200
    const val ANSWERS = 10000
    const val TEXT_ANSWER_BYTES = 64 * 1024
    val kinds = setOf("html", "text", "questionnaire")
    fun id(value: String) = value.matches(Regex("[a-zA-Z0-9_-]{1,80}"))
    fun title(value: String) = value.isNotBlank() && value.length <= 120 && value.none(Char::isISOControl)
}

internal fun galleryUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes)).toString()

/** Bound native metadata fields in UTF-16 units without cutting an emoji surrogate pair. */
internal fun galleryTextPrefix(text: String, maxUnits: Int): String {
    require(maxUnits >= 0)
    var end = minOf(text.length, maxUnits)
    if (end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
    return text.substring(0, end)
}

internal fun galleryHash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun InputStream.galleryReadBounded(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream(minOf(limit, 65536))
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
        if (count == -1) break
        require(out.size() + count <= limit) { "gallery_file_too_large" }
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}

/** Offsets are UTF-8 bytes; reject a split code point instead of replacing it silently. */
internal class GalleryReadOffsetProblem(
    val requestedOffset: Int, val totalBytes: Int, val suggestedOffset: Int, val reason: String,
) : IllegalArgumentException("gallery_read_offset_invalid")

internal fun gallerySlice(bytes: ByteArray, offset: Int, budget: Int = GalleryLimits.READ_BYTES): Pair<String, Int?> {
    if (offset !in 0..bytes.size) throw GalleryReadOffsetProblem(offset, bytes.size, 0, "out_of_range")
    if (offset < bytes.size && bytes[offset].toInt() and 0xc0 == 0x80) {
        var start = offset
        while (start > 0 && bytes[start].toInt() and 0xc0 == 0x80) start--
        throw GalleryReadOffsetProblem(offset, bytes.size, start, "inside_utf8_character")
    }
    var end = minOf(bytes.size, offset + budget)
    while (end > offset && end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
    return galleryUtf8(bytes.copyOfRange(offset, end)) to end.takeIf { it < bytes.size }
}

internal fun parseGalleryQuestionnaire(text: String): GalleryQuestionnaire {
    require(text.toByteArray().size <= GalleryLimits.QUESTIONNAIRE_BYTES) { "gallery_questionnaire_too_large" }
    return galleryJson.decodeFromString<GalleryQuestionnaire>(text).also { form ->
        require(form.version in 1..2 && form.respondent in setOf("human", "ai")) { "gallery_questionnaire_invalid" }
        require(form.description.length <= 8000 && form.questions.size in 1..200) { "gallery_questionnaire_invalid" }
        require(form.questions.map { it.id }.distinct().size == form.questions.size) { "gallery_questionnaire_invalid" }
        form.questions.forEach { q ->
            require(GalleryLimits.id(q.id) && q.text.isNotBlank() && q.text.length <= 4000 && q.type in setOf("text", "single", "multiple")) { "gallery_questionnaire_invalid" }
            require(q.options.size <= 50 && q.options.distinct().size == q.options.size && q.options.all { it.isNotBlank() && it.length <= 500 }) { "gallery_questionnaire_invalid" }
            require(if (q.type == "text") q.options.isEmpty() else q.options.size >= 2) { "gallery_questionnaire_invalid" }
        }
        validateGalleryFormLayout(form)
    }
}

internal class GalleryAnswerProblem(val questionId: String, val reason: String) : IllegalArgumentException("gallery_answers_invalid")

internal fun validateGalleryAnswers(form: GalleryQuestionnaire, answers: Map<String, List<String>>, requiredIds: Set<String>? = null) {
    answers.keys.firstOrNull { id -> form.questions.none { it.id == id } }?.let {
        // Unknown keys may be arbitrary model content: never echo them in diagnostics.
        throw GalleryAnswerProblem("", "unknown_question")
    }
    val visible = visibleGalleryQuestions(form, answers).map { it.id }.toSet()
    form.questions.forEach { q ->
        val values = answers[q.id].orEmpty()
        fun invalid(reason: String): Nothing = throw GalleryAnswerProblem(q.id, reason)
        if(values.size > 50 || values.distinct().size != values.size) invalid("duplicate_or_too_many_values")
        if (q.id !in visible && values.isNotEmpty()) invalid("hidden_question")
        if(q.id in visible && (requiredIds == null || q.id in requiredIds) && q.required && values.none { it.isNotBlank() }) invalid("required")
        if(q.type == "text") {
            if(values.size > 1) invalid("text_requires_one_string")
            if(values.any { it.toByteArray(Charsets.UTF_8).size > GalleryLimits.TEXT_ANSWER_BYTES }) invalid("text_byte_limit")
        } else {
            if(values.any { it !in q.options }) invalid("option_not_in_question")
            if(q.type == "single" && values.size > 1) invalid("single_requires_one_option")
        }
    }
}

internal fun galleryErrorText(error: Throwable, address: HostUserAddress = HostUserAddress()): String = if (error is GalleryReadOffsetProblem) {
    if (error.reason == "out_of_range") "读取位置超出正文范围（共 ${error.totalBytes} 字节）。请从 offset=0 开始，后续直接使用上页 next_offset；不要按字数自行累加。原内容未改动。"
    else "读取位置落在 UTF-8 字符中间。请保持作品 ID 和 revision，将 offset 改为 ${error.suggestedOffset}；正常续读直接使用上页 next_offset，不要按字数猜偏移。原内容未改动。"
} else if(error is GalleryAnswerProblem) {
    val field = error.questionId.takeIf { GalleryLimits.id(it) }?.let { "题目 $it：" }.orEmpty()
    field + when(error.reason) {
        "required" -> "此题必填，请提供非空答案。"
        "text_requires_one_string" -> "文本题须用一个字符串保存，可包含换行；请把多段放在同一数组项内，不要拆成多个答案选项。"
        "text_byte_limit" -> "此题文本超过 64 KiB；原文未截断，答案未提交。"
        "option_not_in_question" -> "选项必须与原题一致，请重新读取该题。"
        "single_requires_one_option" -> "单选题只能填一个选项。"
        "unknown_question" -> "答案包含问卷中不存在的题目 ID，请核对原题。"
        "hidden_question" -> "前面的选择已改变，这道分支题不在本次填写路径中，请移除它的答案。"
        else -> "答案项重复或数量超限，请核对该题。"
    }
} else me.rerere.rikkahub.data.orbis.text.exactTextEditError(error) ?: when (error.message) {
    "gallery_invalid_parameters" -> "参数不完整或类型不正确，请按工具说明填写；作品 ID 和版本须来自 list/read。"
    "gallery_offset_invalid" -> "草稿追加位置与已有字节不匹配，请核对上次 append 返回的 bytes，不要猜偏移或重复追加不同内容。"
    "gallery_body_empty" -> "作品正文不能为空；如要移除整件作品请使用删除入口。"
    "gallery_version_limit" -> "作品已达到版本数量上限，原有内容未改动。"
    "gallery_file_too_large" -> "单件作品最多 16 MiB。长作品可分块写入；原有作品未被覆盖。"
    "gallery_chunk_too_large" -> "单次工具写入最多 32 KiB，请拆分为多块；不是整件作品的上限。"
    "gallery_revision_changed" -> "作品已被修改，请重新读取版本后再保存。"
    "gallery_required_answer" -> "请填写所有标为必填的题目。"
    "gallery_answer_role" -> address.template("不能代填另一方的答案。人类答案只能在原生表单中由本人提交。")
    "gallery_questionnaire_invalid", "gallery_questionnaire_too_large", "gallery_answers_invalid" -> "问卷或答案格式不符合要求，请核对题目、选项与填写对象。"
    "gallery_ai_delete_owner" -> address.template("AI 只能删除自己创建的作品；人类导入的内容请由人类在格子中删除。")
    "gallery_space_low" -> "存储空间不足，未覆盖原作品。请释放空间后再试。"
    "gallery_too_many_drafts" -> "未发布草稿已满，请在格子中打开「管理未发布草稿」核对并丢弃不需要的草稿。已发布作品不受影响。"
    "gallery_catalog_full" -> "格子已达作品或索引保护上限，旧内容未改动。请先导出备份后整理；已删除作品仍保留版本与留痕，不能靠重复删除绕过上限。"
    "gallery_not_found" -> "作品不存在或已删除，请刷新目录。"
    "gallery_url_blocked" -> "只支持公开 HTTPS 问卷地址，不允许账号凭据、内网地址或重定向。可改为导入 HTML 文件。"
    "gallery_no_questions" -> "未找到可识别的题目。可导入结构化问卷 JSON、带输入项的 HTML，或编号 / 问号结尾的纯文本题目。动态网页未执行。"
    "gallery_export_empty" -> "当前格子里还没有可导出的作品。"
    "gallery_zip_too_many_entries" -> "压缩包内文件过多（最多 600 个），请拆分后再导入。"
    "visual_renderer_timeout" -> "离屏渲染预览超时，原作品未受影响；可减少页面脚本耗时或改用 viewport 模式重试。"
    else -> "本次操作未确认完成。原记录不会重置；请刷新核对后再试。"
}
