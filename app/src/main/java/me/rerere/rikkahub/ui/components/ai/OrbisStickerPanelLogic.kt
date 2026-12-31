package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.orbis.OrbisStickerLimits

/** UI normalization only; the repository remains the authoritative validator. Never truncate tags. */
internal fun parseStickerEditorTags(text: String): List<String> =
    text.split(Regex("[,，\\r\\n]+"))
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

internal fun stickerEditorError(tags: List<String>): String? = when {
    tags.isEmpty() -> "请填写表情的含义与适用场合。"
    tags.size > OrbisStickerLimits.MAX_TAGS -> "标签最多 ${OrbisStickerLimits.MAX_TAGS} 项。"
    tags.any { it.length > OrbisStickerLimits.MAX_TAG_LENGTH } ->
        "每项标签最多 ${OrbisStickerLimits.MAX_TAG_LENGTH} 个字符。"
    tags.sumOf(String::length) > OrbisStickerLimits.MAX_TAG_TOTAL_LENGTH ->
        "标签合计最多 ${OrbisStickerLimits.MAX_TAG_TOTAL_LENGTH} 个字符。"
    else -> null
}

internal fun stickerAiNoteError(note: String): String? {
    val clean = note.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim()
    return when {
        clean.length > OrbisStickerLimits.MAX_AI_NOTE_LENGTH ->
            "给 AI 的表情备注最多 ${OrbisStickerLimits.MAX_AI_NOTE_LENGTH} 个字符。"
        clean.any {
            Character.isISOControl(it) || it in listOf(
                '\u202a', '\u202b', '\u202c', '\u202d', '\u202e',
                '\u2066', '\u2067', '\u2068', '\u2069',
            )
        } -> "给 AI 的表情备注不能包含控制字符。"
        else -> null
    }
}

/** Keep the last outcome and the current blocker visible; neither proves a send succeeded. */
internal fun stickerPanelFeedback(notice: String?, busy: Boolean, writeBlocked: Boolean,
    hasSendCallback: Boolean, sendEnabled: Boolean, sendUnavailableReason: String?): List<String> =
    listOfNotNull(
        notice,
        when {
            writeBlocked -> "表情库需要重新核验，暂时不能选择或发送；原内容保留。"
            busy -> "正在处理本张表情，请稍后再点选；不会自动补发。"
            hasSendCallback && !sendEnabled -> sendUnavailableReason ?: "当前不能发送；不会排队或自动补发。"
            else -> null
        },
    ).filter(String::isNotBlank).distinct()

/**
 * Only dim a sticker tile when interaction is genuinely unavailable (busy, write-blocked,
 * send disabled in send mode, or confirmed missing image). Transient initial file lookup while
 * scrolling a lazy grid must not flash or dim tiles to 0.58 alpha.
 */
internal fun shouldDimStickerTile(
    busy: Boolean,
    writeBlocked: Boolean,
    managing: Boolean,
    hasSendCallback: Boolean,
    sendEnabled: Boolean,
    fileResolved: Boolean,
    fileLoading: Boolean,
): Boolean {
    if (busy || writeBlocked) return true
    if (!managing && hasSendCallback && !sendEnabled) return true
    return !fileLoading && !fileResolved
}
