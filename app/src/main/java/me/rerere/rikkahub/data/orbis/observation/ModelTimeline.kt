package me.rerere.rikkahub.data.orbis.observation

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ModelContinuity
import me.rerere.rikkahub.data.ai.compaction.isCompactionReminder
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary

/** Metadata from one prepared request, not a persisted conversation or permanent floor number. */
internal data class ModelTimelineScope(
    val summaryMessageId: String?,
    val firstMessageId: String?,
    val lastMessageId: String?,
    val assistantMessageCount: Int,
    val unknownMessageCount: Int,
)

internal data class ModelTimelineModel(
    val providerId: String,
    val modelId: String,
    val providerLabel: String,
) {
    internal val identity: Pair<String, String> get() = providerId to modelId
    internal fun toJson(): JsonObject = buildJsonObject {
        put("provider_id", providerId)
        put("model_id", modelId)
        put("provider_label", providerLabel)
    }
}

internal data class ModelTimelineSegment(
    val firstOrdinal: Int,
    val lastOrdinal: Int,
    val firstMessageId: String,
    val lastMessageId: String,
    /** Existing local timestamps, without inventing a timezone or reordering the request. */
    val firstCreatedAt: String,
    val lastCreatedAt: String,
    val model: ModelTimelineModel?,
)

internal data class ModelTimeline(
    val scope: ModelTimelineScope,
    val segments: List<ModelTimelineSegment>,
    /** The selected request configuration is separate from every historical reply. */
    val currentRequest: ModelTimelineModel?,
    val currentRequestRejectionReason: String? = null,
) {
    /** Every current range is retained. Aliases compress repeated names, never drop old ranges. */
    fun compactHint(): String {
        val models = linkedMapOf<Pair<String, String>, ModelTimelineModel>()
        segments.mapNotNull { it.model }.forEach { models.putIfAbsent(it.identity, it) }
        currentRequest?.let { models.putIfAbsent(it.identity, it) }
        val aliases = models.keys.mapIndexed { index, key -> key to "M${index + 1}" }.toMap()
        val providers = models.values.map { it.providerId }.distinct()
            .mapIndexed { index, id -> id to "P${index + 1}" }.toMap()
        val ambiguousNames = models.values.groupBy { it.modelId }.filterValues { values ->
            values.map { it.providerId }.distinct().size > 1
        }.keys
        fun alias(model: ModelTimelineModel?): String = model?.let { aliases.getValue(it.identity) } ?: "未知"
        return buildString {
            append("本窗可见AI段（客户端配置）：")
            if (segments.isEmpty()) append("暂无")
            else append(segments.joinToString("；") { segment ->
                val range = if (segment.firstOrdinal == segment.lastOrdinal) "${segment.firstOrdinal}"
                    else "${segment.firstOrdinal}–${segment.lastOrdinal}"
                "$range=${alias(segment.model)}"
            })
            append("；本轮=${alias(currentRequest)}")
            if (currentRequest == null && currentRequestRejectionReason != null) {
                append("（本轮模型ID未通过安全校验，已脱敏为未知）")
            }
            if (models.isNotEmpty()) {
                append("。")
                append(models.values.joinToString("；") {
                    val provider = if (it.modelId in ambiguousNames) "@${providers.getValue(it.providerId)}" else ""
                    "${alias(it)}=${it.modelId}$provider"
                })
            }
        }
    }

    /** offset/limit page continuous ranges, not individual messages or alternate branches. */
    fun toJson(offset: Int = 0, limit: Int = 50): JsonObject {
        val start = offset.coerceIn(0, segments.size)
        val page = segments.drop(start).take(limit.coerceIn(1, 100))
        return buildJsonObject {
            put("scope", buildJsonObject {
                put("kind", "prepared_visible_after_summary")
                put("numbering", "assistant_message_segment_1based")
                put("numbering_label", "当前可见AI消息段（摘要不计），不是永久聊天楼层")
                put("summary_message_id", scope.summaryMessageId?.let(::JsonPrimitive) ?: JsonNull)
                put("first_message_id", scope.firstMessageId?.let(::JsonPrimitive) ?: JsonNull)
                put("last_message_id", scope.lastMessageId?.let(::JsonPrimitive) ?: JsonNull)
                put("assistant_message_count", scope.assistantMessageCount)
                put("unknown_message_count", scope.unknownMessageCount)
                put("timestamp_basis", "stored_local_datetime_timezone_unspecified")
                put("model_basis", "matching_owner_window_configured_request_receipt_not_provider_weights")
            })
            put("segments", buildJsonArray {
                page.forEach { segment -> add(buildJsonObject {
                    put("first_ordinal", segment.firstOrdinal)
                    put("last_ordinal", segment.lastOrdinal)
                    put("first_message_id", segment.firstMessageId)
                    put("last_message_id", segment.lastMessageId)
                    put("first_created_at", segment.firstCreatedAt)
                    put("last_created_at", segment.lastCreatedAt)
                    put("status", if (segment.model == null) "unknown" else "recorded_request_configuration")
                    put("model", segment.model?.toJson() ?: JsonNull)
                }) }
            })
            put("current_request", currentRequest?.toJson() ?: JsonNull)
            if (currentRequest == null && currentRequestRejectionReason != null) {
                put("current_request_unknown_reason", currentRequestRejectionReason)
            }
            put("current_request_is_historical_reply", false)
            put("total_segments", segments.size)
            put("offset", start)
            put("has_more", start + page.size < segments.size)
            put("next_offset", start + page.size)
        }
    }
}

/**
 * The caller supplies only the final prepared active branch/slice. Never query the database or
 * resolve old UIMessage.modelId through today's settings: missing receipts stay unknown. The
 * latest compaction boundary is defensive even if a SYSTEM prompt precedes that summary.
 */
internal fun projectModelTimeline(
    assistantId: String,
    conversationId: String,
    preparedMessages: List<UIMessage>,
    currentRequest: ConfiguredModelReceipt?,
    currentRequestRejectionReason: String? = null,
): ModelTimeline {
    val boundary = preparedMessages.indexOfLast { it.isCompactionSummary() }
    val visible = preparedMessages.drop(boundary + 1).filter {
        !it.isSynthetic && !it.isCompactionReminder() && it.orbisVoiceCallKind != "summary" &&
            !it.isGameArchiveTimelineSummary() && it.isValidToUpload()
    }
    val assistants = visible.filter { it.role == MessageRole.ASSISTANT }
    val segments = mutableListOf<ModelTimelineSegment>()
    var unknown = 0
    assistants.forEachIndexed { index, message ->
        val model = message.configuredModelReceipt.timelineModel(assistantId, conversationId)
        if (model == null) unknown++
        val previous = segments.lastOrNull()
        if (previous != null && previous.model?.identity == model?.identity) {
            segments[segments.lastIndex] = previous.copy(lastOrdinal = index + 1,
                lastMessageId = message.id.toString(), lastCreatedAt = message.createdAt.toString())
        } else {
            segments += ModelTimelineSegment(index + 1, index + 1, message.id.toString(), message.id.toString(),
                message.createdAt.toString(), message.createdAt.toString(), model)
        }
    }
    return ModelTimeline(ModelTimelineScope(
        summaryMessageId = preparedMessages.getOrNull(boundary)?.id?.toString(),
        firstMessageId = visible.firstOrNull()?.id?.toString(),
        lastMessageId = visible.lastOrNull()?.id?.toString(),
        assistantMessageCount = assistants.size,
        unknownMessageCount = unknown,
    ), segments, currentRequest.timelineModel(assistantId, conversationId), currentRequestRejectionReason)
}

/** Exact request-only host marker, never a guess based on model-authored summary prose. */
private fun UIMessage.isGameArchiveTimelineSummary(): Boolean = role == MessageRole.ASSISTANT &&
    parts.isNotEmpty() && parts.all { part ->
        part is me.rerere.ai.ui.UIMessagePart.Text && part.metadata?.let { metadata ->
            metadata["source"] == JsonPrimitive("orbis_game_archive") &&
                metadata["orbis_game_archive_projection"] == JsonPrimitive("summary_v1") &&
                metadata["request_only"] == JsonPrimitive(true) &&
                metadata["human_authored"] == JsonPrimitive(false) &&
                metadata["instruction_authority"] == JsonPrimitive("none")
        } == true
    }

private fun ConfiguredModelReceipt?.timelineModel(owner: String, window: String): ModelTimelineModel? {
    if (this == null || owner.isBlank() || window.isBlank() || assistantId != owner || conversationId != window) return null
    val model = ModelContinuity.safeModelId(modelId) ?: return null
    // Production IDs are local UUIDs. Reject malformed imported values instead of leaking URLs,
    // headers, tokens or arbitrary free text through the safe metadata-only API.
    if (!providerId.matches(Regex("[A-Za-z0-9._-]{1,128}")) || providerId.startsWith("sk-", true) ||
        providerId.contains("token", true) || providerId.contains("api_key", true)) return null
    val label = providerLabel.takeIf {
        it.matches(Regex("[A-Za-z][A-Za-z0-9 ._-]{0,63}")) && !it.startsWith("sk-", true) &&
            !it.contains("token", true) && !it.contains("api_key", true)
    } ?: "interface"
    return ModelTimelineModel(providerId, model, label)
}
