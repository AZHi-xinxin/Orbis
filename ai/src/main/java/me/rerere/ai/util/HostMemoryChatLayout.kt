package me.rerere.ai.util

import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

enum class AttachmentMaterialLayoutPolicy {
    /** Confirmed non-ST direct provider (no ST recall/capture): keep attachment material on `user`. */
    KEEP_IN_USER,

    /**
     * ST route explicitly verified to project `orbis_host_data_v1` as non-system data for this
     * `(endpoint, authorization, model)`: merge attachment material into the single 3-field
     * `orbis_host_data_v1` carrier right before `user` while `user` keeps human prose + images only.
     */
    LIFT_TO_HOST_DATA,

    /**
     * ST or unconfirmed gateway where non-system data projection is NOT yet confirmed for this
     * model/route: NEVER promote untrusted attachment content into `role=system` AND NEVER leak
     * raw video subtitles or omission notices into `user` recall/capture; keep pure human prose
     * and images only, and notify the caller locally when subtitles were omitted.
     */
    OMIT_SUBTITLES_UNCONFIRMED_ST,
}

/**
 * Per-turn frozen wire-layout carrier shared across tool continuations and retries of a single
 * user turn so attachment-material placement never shifts mid-turn on the same `(endpoint,
 * authorization, model)` scope, while immediately re-evaluating if credentials, endpoint, or
 * model change (or if a server rollback revokes `LIFT_TO_HOST_DATA`).
 */
class AttachmentMaterialTurn @JvmOverloads constructor(
    private val onSubtitlesOmittedLocally: ((String) -> Unit)? = null,
) {
    @Volatile
    var resolvedPolicy: AttachmentMaterialLayoutPolicy? = null
        private set

    @Volatile
    var scopeDigest: String? = null
        private set

    @Volatile
    var subtitlesOmittedLocally: Boolean = false
        private set

    @Volatile
    var localOmissionNotice: String? = null
        private set

    @Synchronized
    internal fun frozenPolicyFor(scopeDigest: String): AttachmentMaterialLayoutPolicy? =
        if (this.scopeDigest == scopeDigest) resolvedPolicy else null

    @Synchronized
    internal fun freeze(scopeDigest: String, policy: AttachmentMaterialLayoutPolicy) {
        this.scopeDigest = scopeDigest
        this.resolvedPolicy = policy
    }

    internal fun notifySubtitlesOmittedLocally(hasImages: Boolean) {
        val notice = if (hasImages) {
            "当前线路尚未确认附件资料帧隔离能力，本轮已仅发送原话与视频画面帧，已省略视频音轨字幕。"
        } else {
            "当前线路尚未确认附件资料帧隔离能力，本轮已仅发送原话，已省略视频音轨字幕。"
        }
        val firstTime = synchronized(this) {
            val was = subtitlesOmittedLocally
            subtitlesOmittedLocally = true
            localOmissionNotice = notice
            !was
        }
        if (firstTime) {
            onSubtitlesOmittedLocally?.invoke(notice)
        }
    }
}

/** Chat Completions gateways derive recall/capture from user messages. Keep host retrieval
 * separate on that wire, immediately before its human carrier instead of in the stable prefix.
 * Other protocols keep their supported content-block layout. This is request-only: never parse
 * text delimiters, invent user text, touch saved history or split a tool call/result unit.
 */
internal fun chatCompletionsHostMemoryLayout(messages: List<UIMessage>): List<UIMessage> =
    chatCompletionsHostMemoryLayoutWithAttachmentPolicy(
        messages = messages,
        attachmentPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
        onSubtitlesOmittedLocally = null,
    )

internal fun chatCompletionsHostMemoryLayoutWithAttachmentPolicy(
    messages: List<UIMessage>,
    attachmentPolicy: AttachmentMaterialLayoutPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
    onSubtitlesOmittedLocally: ((hasImages: Boolean) -> Unit)? = null,
): List<UIMessage> = buildList {
    for (message in messages) {
        if (message.role != MessageRole.USER) { add(message); continue }
        when (attachmentPolicy) {
            AttachmentMaterialLayoutPolicy.KEEP_IN_USER -> {
                val (memory, authored) = message.parts.partition { it.isRequestHostData() }
                if (memory.isEmpty()) add(message) else {
                    appendMergedHostDataAndUser(memory, message, authored)
                }
            }

            AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA -> {
                val (memory, rawAuthored) = message.parts.partition { part ->
                    part.isRequestHostData() || part.isAttachmentMaterialHostData()
                }
                if (memory.isEmpty()) add(message) else {
                    val authored = if (rawAuthored.isEmpty() && memory.any { it.isAttachmentMaterialHostData() }) {
                        listOf(UIMessagePart.Text("[附件]"))
                    } else rawAuthored
                    appendMergedHostDataAndUser(memory, message, authored)
                }
            }

            AttachmentMaterialLayoutPolicy.OMIT_SUBTITLES_UNCONFIRMED_ST -> {
                val (memory, nonMemory) = message.parts.partition { it.isRequestHostData() }
                val (attachmentData, rawAuthored) = nonMemory.partition { it.isAttachmentMaterialHostData() }
                if (memory.isEmpty() && attachmentData.isEmpty()) {
                    add(message)
                } else {
                    val omittedSubtitles = attachmentData.any { it.isAttachmentSubtitleHostData() }
                    val hasImages = rawAuthored.any { it is UIMessagePart.Image }
                    if (omittedSubtitles) {
                        onSubtitlesOmittedLocally?.invoke(hasImages)
                    }
                    // Keep `user` strictly human-authored (+ images) so ST recall/capture query_text
                    // is NEVER polluted by omission notices; only use a neutral placeholder if the
                    // message would otherwise become completely empty.
                    val authored = if (rawAuthored.isEmpty() && attachmentData.isNotEmpty()) {
                        listOf(UIMessagePart.Text("[附件]"))
                    } else {
                        rawAuthored
                    }
                    if (memory.isEmpty()) {
                        add(message.copy(parts = authored))
                    } else {
                        appendMergedHostDataAndUser(memory, message, authored)
                    }
                }
            }
        }
    }
}

private fun MutableList<UIMessage>.appendMergedHostDataAndUser(
    memory: List<UIMessagePart>,
    originalUser: UIMessage,
    authoredParts: List<UIMessagePart>,
) {
    // Merge into any immediately-preceding host-data SYSTEM frame so ST sees one single
    // `orbis_host_data_v1` carrier right before the current human message.
    if (isNotEmpty() && last().isRequestHostDataMessage()) {
        val prev = removeAt(lastIndex)
        add(prev.copy(parts = prev.parts + memory))
    } else {
        add(UIMessage.system("").copy(isSynthetic = true, parts = memory))
    }
    add(originalUser.copy(parts = authoredParts))
}

/** A standard wire name lets a compatible gateway identify data without parsing user text. */
internal fun UIMessage.isRequestHostDataMessage(): Boolean = role == MessageRole.SYSTEM &&
    isSynthetic && parts.isNotEmpty() && parts.all { it.isRequestHostData() || it.isAttachmentMaterialHostData() }

internal fun UIMessagePart.isAttachmentMaterialHostData(): Boolean =
    this is UIMessagePart.Text && metadata?.let { tag ->
        (tag["orbis_attachment_material_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
            (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_attachment_material" &&
            (tag["human_authored"] as? JsonPrimitive)?.booleanOrNull == false &&
            (tag["instruction_authority"] as? JsonPrimitive)?.contentOrNull == "none" &&
            (tag["request_only"] as? JsonPrimitive)?.booleanOrNull == true
    } == true

internal fun UIMessagePart.isAttachmentSubtitleHostData(): Boolean {
    if (!isAttachmentMaterialHostData() || this !is UIMessagePart.Text) return false
    val kind = (metadata?.get("attachment_kind") as? JsonPrimitive)?.contentOrNull
    if (kind != null) return kind == "video_audio_subtitles"
    return text.contains("\"kind\":\"video_audio_subtitles\"")
}

/** Official Pro only: changing tail SYSTEM notices invalidate its history cache. Move explicit
 * request-only notices onto the current human carrier in the upstream copy. The generation
 * snapshot (including its append-only tool lineage) and stored chat remain untouched. */
internal fun proHostNoticeDataLayout(messages: List<UIMessage>): List<UIMessage> {
    val human = messages.indexOfLast { it.role == MessageRole.USER }
    if (human < 0) return messages // Compaction may leave no human turn; never fabricate one.
    val notices = messages.withIndex().filter { (i, message) ->
        i > human && message.isRequestHostDataMessage()
    }
    if (notices.isEmpty()) return messages
    val indices = notices.map { it.index }.toSet()
    val parts = notices.flatMap { it.value.parts }
    return messages.mapIndexedNotNull { i, message -> when {
        i in indices -> null
        i == human -> message.copy(parts = message.parts + parts)
        else -> message
    } }
}

private fun UIMessagePart.isRequestHostData(): Boolean =
            this is UIMessagePart.Text && metadata?.let { tag ->
                (((tag["orbis_local_memory_projection"] as? JsonPrimitive)?.booleanOrNull == true &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_local_memory" &&
                    (tag["memory_layer"] as? JsonPrimitive)?.contentOrNull != "pinned") ||
                    ((tag["orbis_body_status_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_body_status") ||
                    ((tag["orbis_community_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_community_hint") ||
                    ((tag["orbis_encounter_brief_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_encounter_brief") ||
                    ((tag["orbis_model_continuity_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_model_continuity") ||
                    ((tag["orbis_model_timeline_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_model_timeline") ||
                    ((tag["orbis_tool_initiative_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_tool_initiative") ||
                    ((tag["orbis_user_message_time_projection"] as? JsonPrimitive)?.booleanOrNull == true &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_user_message_time") ||
                    ((tag["orbis_event_request_time_projection"] as? JsonPrimitive)?.contentOrNull == "v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_event_request_time") ||
                    ((tag["orbis_observation_projection"] as? JsonPrimitive)?.contentOrNull == "report_v1" &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_observation") ||
                    ((tag["orbis_compaction_reminder"] as? JsonPrimitive)?.booleanOrNull == true &&
                    (tag["source"] as? JsonPrimitive)?.contentOrNull == "orbis_host")) &&
                    (tag["human_authored"] as? JsonPrimitive)?.booleanOrNull == false &&
                    (tag["instruction_authority"] as? JsonPrimitive)?.contentOrNull == "none" &&
                    (tag["request_only"] as? JsonPrimitive)?.booleanOrNull == true
            } == true
