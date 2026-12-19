package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickerRepository

internal const val ORBIS_STICKER_CAPTION_MARKER = "orbis_sticker_caption"

/** Identifies hidden-in-bubble context text attached alongside a human-sent sticker image for AI recognition. */
internal fun UIMessagePart.isOrbisStickerCaption(): Boolean =
    this is UIMessagePart.Text && (metadata?.get(ORBIS_STICKER_CAPTION_MARKER) as? JsonPrimitive)?.booleanOrNull == true

private fun sanitizeStickerCaptionField(raw: String): String =
    raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        .replace('{', '｛').replace('}', '｝')
        .replace('<', '＜').replace('>', '＞')
        .trim()

/**
 * Builds concise data-only context text accompanying a human-sent sticker image so vision models
 * know who/what the sticker represents (e.g., AI's own persona image) in addition to seeing the pixels.
 * Returns null when neither the global setting nor per-sticker note/opt-in requests attaching text.
 */
internal fun buildOrbisStickerCaptionText(
    sticker: OrbisSticker,
    includeGlobalTags: Boolean,
): String? {
    val cleanNote = sanitizeStickerCaptionField(sticker.aiNote)
    val shouldAttach = includeGlobalTags || sticker.sendNoteWithImage || cleanNote.isNotEmpty()
    if (!shouldAttach) return null
    val cleanTags = sticker.tags.map(::sanitizeStickerCaptionField).filter { it.isNotEmpty() }
    if (cleanNote.isEmpty() && cleanTags.isEmpty()) return null
    val segments = buildList {
        if (cleanNote.isNotEmpty()) add("形象/语境：$cleanNote")
        if (cleanTags.isNotEmpty()) add("标签：${cleanTags.joinToString("、")}")
    }
    return "[表情包备注（${sticker.id}）] ${segments.joinToString("；")}"
}

/** Only fixed, user-facing validation messages use this type; IO diagnostics stay private. */
internal class OrbisStickerSendNotice(val userMessage: String) : Exception()

internal enum class OrbisStickerSendMode { IMAGE, TEXT_REFERENCE }

internal enum class OrbisStickerSendOutcome { IMAGE_SENT, TEXT_REFERENCE_SENT, IGNORED }

internal fun resolveOrbisStickerSendMode(supportsImageInput: Boolean): OrbisStickerSendMode =
    if (supportsImageInput) OrbisStickerSendMode.IMAGE else OrbisStickerSendMode.TEXT_REFERENCE

/** A fast second tap must not become a duplicate even if the first job already failed/finished. */
internal fun isOrbisStickerTapDebounced(nowMillis: Long, acceptedAtMillis: Long?): Boolean =
    acceptedAtMillis != null && nowMillis >= acceptedAtMillis && nowMillis - acceptedAtMillis < 600L

/** No draft mutation and no model-generated reference expansion: only an explicit tile tap. */
internal fun orbisStickerImageParts(
    imageUrl: String,
    captionText: String? = null,
    stickerId: String? = null,
): List<UIMessagePart> {
    require(imageUrl.startsWith("file:"))
    val image = UIMessagePart.Image(imageUrl)
    val cleanCaption = captionText?.trim()?.takeIf { it.isNotEmpty() } ?: return listOf(image)
    val meta = buildJsonObject {
        put(ORBIS_STICKER_CAPTION_MARKER, true)
        if (!stickerId.isNullOrBlank() && OrbisStickerRepository.validId(stickerId)) {
            put("sticker_id", stickerId)
        }
    }
    return listOf(image, UIMessagePart.Text(cleanCaption, metadata = meta))
}

/** Explicit fallback for text-only models (Plan A): sends validated "(表情包:stXXXXXX)" reference + optional tag/note snapshot. */
internal fun orbisStickerReferenceParts(
    id: String,
    tags: List<String>? = null,
    aiNote: String = "",
): List<UIMessagePart> {
    require(OrbisStickerRepository.validId(id)) { "invalid sticker id" }
    val text = if (!tags.isNullOrEmpty()) stickerDraftText(id, tags, aiNote) else "(表情包:$id)"
    return listOf(UIMessagePart.Text(text))
}

internal fun canSendOrbisStickerNow(
    generating: Boolean,
    submitting: Boolean,
    queued: Boolean,
    pendingTool: Boolean,
): Boolean = orbisStickerSendUnavailableReason(generating = generating, submitting = submitting,
    queued = queued, pendingTool = pendingTool) == null

/** A pause alone is not an admission decision: the service must persist explicit fresh-input preparation. */
internal fun orbisStickerSendUnavailableReason(
    generating: Boolean = false,
    submitting: Boolean = false,
    queued: Boolean = false,
    pendingTool: Boolean = false,
    editing: Boolean = false,
    voiceUnavailable: Boolean = false,
    recording: Boolean = false,
): String? = when {
    voiceUnavailable -> "通话仍在进行或收尾，请结束后重新点选表情；不会自动补发。"
    recording -> "正在录音或识别，请结束后重新点选表情；不会自动补发。"
    editing -> "正在编辑消息，请完成或取消编辑后再发送表情。"
    generating -> "当前回复尚未结束，请完成或停止本轮后再发送表情。"
    submitting -> "上一条输入正在保存，请稍后重新点选表情。"
    queued -> "还有待发或正在编辑的队列消息，请先处理；表情不会插队或自动补发。"
    pendingTool -> "当前工具操作尚未结束，请处理完成后重新点选表情。"
    else -> null
}
