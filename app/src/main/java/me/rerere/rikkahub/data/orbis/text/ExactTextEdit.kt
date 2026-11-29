package me.rerere.rikkahub.data.orbis.text

import java.nio.CharBuffer

/** Literal, unique replacement: no regex, normalization, guessed offsets or replace-all. */
internal fun replaceUniqueText(original: String, oldText: String, newText: String): String {
    require(oldText.isNotEmpty()) { "text_edit_empty_match" }
    require(oldText.length <= 32 * 1024 && newText.length <= 32 * 1024) { "text_edit_too_large" }
    val encoder = Charsets.UTF_8.newEncoder()
    require(encoder.canEncode(CharBuffer.wrap(oldText)) && encoder.canEncode(CharBuffer.wrap(newText))) { "text_edit_invalid_unicode" }
    require(oldText.toByteArray().size + newText.toByteArray().size <= 32 * 1024) { "text_edit_too_large" }
    require(oldText != newText) { "text_edit_no_change" }
    val start = original.indexOf(oldText)
    require(start >= 0) { "text_edit_not_found" }
    // Search from the next character, so overlapping matches are ambiguous too (aa in aaa).
    require(original.indexOf(oldText, start + 1) < 0) { "text_edit_ambiguous" }
    return original.replaceRange(start, start + oldText.length, newText)
}

internal fun exactTextEditError(error: Throwable): String? = when (error.message) {
    "text_edit_empty_match" -> "原文 old_text 不能为空。请先读取要修改的句子；插入内容时保留相邻原文作为定位。"
    "text_edit_too_large" -> "局部修改的 old_text 与 new_text 合计最多 32 KiB，请缩小到要修改的片段。"
    "text_edit_invalid_unicode" -> "片段包含不完整的文字或表情字符，请重新读取并保留完整字符。"
    "text_edit_no_change" -> "新旧片段相同，没有需要保存的修改。"
    "text_edit_not_found" -> "没有找到完全一致的原文，内容未改动。请重新读取，保留原有标点、空格和换行后再修改。"
    "text_edit_ambiguous" -> "原文出现不止一次，内容未改动。请在 old_text 中加入前后文定位唯一一处，new_text 保留这些前后文。"
    else -> null
}
