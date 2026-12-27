package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickerRepository

internal const val ORBIS_STICKER_CAPTION_MARKER = "orbis_sticker_caption"
internal const val ORBIS_STICKER_ATTACHMENT_URL_KEY = "orbis_sticker_attachment_url"
internal const val ORBIS_STICKER_PAIR_ID_KEY = "orbis_sticker_pair_id"
internal const val ORBIS_STICKER_ID_META_KEY = "sticker_id"

/** Identifies hidden-in-bubble context text attached alongside a human-sent sticker image for AI recognition. */
internal fun UIMessagePart.isOrbisStickerCaption(): Boolean =
    this is UIMessagePart.Text && (metadata?.get(ORBIS_STICKER_CAPTION_MARKER) as? JsonPrimitive)?.booleanOrNull == true

internal fun UIMessagePart.orbisStickerAttachmentUrl(): String? =
    (this as? UIMessagePart.Text)?.metadata?.get(ORBIS_STICKER_ATTACHMENT_URL_KEY)?.let {
        (it as? JsonPrimitive)?.contentOrNull
    }

internal fun UIMessagePart.orbisStickerPairId(): String? =
    metadata?.get(ORBIS_STICKER_PAIR_ID_KEY)?.let {
        (it as? JsonPrimitive)?.contentOrNull
    }

internal fun UIMessagePart.orbisStickerCaptionId(): String? =
    (this as? UIMessagePart.Text)?.metadata?.get(ORBIS_STICKER_ID_META_KEY)?.let {
        (it as? JsonPrimitive)?.contentOrNull
    }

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

internal enum class OrbisStickerDraftAttachOutcome { IMAGE_ATTACHED, TEXT_REFERENCE_ATTACHED, IGNORED }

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
    val cleanCaption = captionText?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanCaption == null) return listOf(UIMessagePart.Image(imageUrl))
    // Stable pair ID survives message fork/copy where attachment URLs are rewritten.
    val pairId = java.util.UUID.randomUUID().toString()
    val image = UIMessagePart.Image(
        url = imageUrl,
        metadata = buildJsonObject {
            put(ORBIS_STICKER_PAIR_ID_KEY, pairId)
            if (!stickerId.isNullOrBlank() && OrbisStickerRepository.validId(stickerId)) {
                put(ORBIS_STICKER_ID_META_KEY, stickerId)
            }
        },
    )
    val meta = buildJsonObject {
        put(ORBIS_STICKER_CAPTION_MARKER, true)
        put(ORBIS_STICKER_PAIR_ID_KEY, pairId)
        put(ORBIS_STICKER_ATTACHMENT_URL_KEY, imageUrl)
        if (!stickerId.isNullOrBlank() && OrbisStickerRepository.validId(stickerId)) {
            put(ORBIS_STICKER_ID_META_KEY, stickerId)
        }
    }
    return listOf(image, UIMessagePart.Text(cleanCaption, metadata = meta))
}

/** Formats a validated standalone sticker reference snippet for composer text drafts (text-only models). */
internal fun orbisStickerDraftSnippet(
    id: String,
    tags: List<String>? = null,
    aiNote: String = "",
): String {
    require(OrbisStickerRepository.validId(id)) { "invalid sticker id" }
    return if (!tags.isNullOrEmpty()) stickerDraftText(id, tags, aiNote) else "(表情包:$id)"
}

/**
 * Appends a standalone sticker snippet onto an existing text draft so it always occupies its own
 * line(s) for [splitOrbisStickerReferences] and leaves the cursor on a fresh trailing line so
 * subsequent typing never corrupts the tag JSON line.
 */
internal fun appendOrbisStickerDraftText(existing: String, stickerText: String): String {
    val cleanSticker = stickerText.trim('\r', '\n')
    if (cleanSticker.isEmpty()) return existing
    return when {
        existing.isEmpty() -> "$cleanSticker\n"
        existing.endsWith('\n') -> "$existing$cleanSticker\n"
        else -> "$existing\n$cleanSticker\n"
    }
}

/**
 * Removes an attachment part from draft messageContent, also dropping any paired hidden sticker caption:
 * 1) Matches by stable [ORBIS_STICKER_PAIR_ID_KEY] (survives message forks where file URLs change),
 * 2) Falls back to [ORBIS_STICKER_ATTACHMENT_URL_KEY] match,
 * 3) Falls back to immediately adjacent legacy/forked caption (at removedIndex + 1) whose stored URL
 *    does not belong to any other remaining image part.
 */
internal fun removeOrbisStickerPartAndCaption(
    parts: List<UIMessagePart>,
    removedPart: UIMessagePart,
): List<UIMessagePart> {
    val removedIndex = parts.indexOf(removedPart)
    if (removedIndex < 0) return parts
    val removedImage = removedPart as? UIMessagePart.Image
    val removedPairId = removedImage?.orbisStickerPairId()
    val removedImageUrl = removedImage?.url
    val remainingImageUrls = parts.mapIndexedNotNull { idx, part ->
        if (idx != removedIndex && part is UIMessagePart.Image) part.url else null
    }.toSet()
    val remainingPairIds = parts.mapIndexedNotNull { idx, part ->
        if (idx != removedIndex && part is UIMessagePart.Image) part.orbisStickerPairId() else null
    }.toSet()

    return parts.filterIndexed { idx, candidate ->
        if (idx == removedIndex) return@filterIndexed false
        if (removedImage == null || !candidate.isOrbisStickerCaption()) return@filterIndexed true
        val candPairId = candidate.orbisStickerPairId()
        if (removedPairId != null && candPairId == removedPairId) return@filterIndexed false
        val candUrl = candidate.orbisStickerAttachmentUrl()
        if (removedImageUrl != null && candUrl == removedImageUrl) return@filterIndexed false
        // Legacy (pre-pair-id) or forked message (rewritten URL) adjacent caption directly following the removed image:
        val adjacentOrphan = idx == removedIndex + 1 &&
            (candPairId == null || candPairId !in remainingPairIds) &&
            (candUrl == null || candUrl !in remainingImageUrls)
        !adjacentOrphan
    }
}

/** Explicit fallback for text-only models (Plan A): sends validated "(表情包:stXXXXXX)" reference + optional tag/note snapshot. */
internal fun orbisStickerReferenceParts(
    id: String,
    tags: List<String>? = null,
    aiNote: String = "",
): List<UIMessagePart> = listOf(UIMessagePart.Text(orbisStickerDraftSnippet(id, tags, aiNote)))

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
