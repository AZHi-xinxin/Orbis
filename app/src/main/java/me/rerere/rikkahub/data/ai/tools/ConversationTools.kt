package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalDate
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.uuid.Uuid

internal data class ConversationSearchTimeRange(
    val timeFrom: Instant? = null,
    val timeTo: Instant? = null,
)

private val UNIX_SECONDS_REGEX = Regex("^-?\\d+$")
private val DATE_SPACE_TIME_REGEX = Regex("^(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2}.*)$")

private fun hasExplicitSeconds(normalizedIso: String): Boolean {
    val timePart = normalizedIso.substringAfter('T', "")
        .substringBefore('[')
        .substringBefore('Z')
        .substringBefore('z')
        .substringBefore('+')
        .substringBefore('-')
    return timePart.count { it == ':' } >= 2
}

internal fun parseConversationSearchTimeRange(
    args: JsonObject,
    zoneId: ZoneId = ZoneId.systemDefault(),
): ConversationSearchTimeRange {
    val timeFrom = parseConversationSearchTimeBound(args["time_from"], "time_from", isEndBound = false, zoneId = zoneId)
    val timeTo = parseConversationSearchTimeBound(args["time_to"], "time_to", isEndBound = true, zoneId = zoneId)
    if (timeFrom != null && timeTo != null && timeFrom.isAfter(timeTo)) {
        throw IllegalArgumentException("time_from 不能晚于 time_to")
    }
    return ConversationSearchTimeRange(timeFrom = timeFrom, timeTo = timeTo)
}

internal fun parseConversationSearchTimeBound(
    element: JsonElement?,
    fieldName: String,
    isEndBound: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Instant? {
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("$fieldName 必须是带时区的 ISO-8601 时间字符串或 Unix 秒数")
    if (!primitive.isString && primitive.booleanOrNull != null) {
        throw IllegalArgumentException("$fieldName 必须是带时区的 ISO-8601 时间字符串或 Unix 秒数")
    }
    val raw = primitive.content.trim()
    if (raw.isEmpty()) return null
    if (!primitive.isString || UNIX_SECONDS_REGEX.matches(raw)) {
        val seconds = raw.toLongOrNull()
            ?: throw IllegalArgumentException("$fieldName 的 Unix 秒必须是整数（如 1766160000）")
        if (seconds >= 100_000_000_000L || seconds <= -100_000_000_000L) {
            throw IllegalArgumentException(
                "$fieldName 看起来是毫秒级时间戳，请传 Unix 秒（如 1766160000）或带时区的 ISO-8601 时间（如 2026-12-20T00:00:00+08:00）"
            )
        }
        if (seconds !in -62_135_596_800L..253_402_300_799L) {
            throw IllegalArgumentException("$fieldName 超出可解析的时间范围")
        }
        return if (isEndBound) Instant.ofEpochSecond(seconds, 999_999_999L) else Instant.ofEpochSecond(seconds)
    }

    val normalized = DATE_SPACE_TIME_REGEX.matchEntire(raw)?.let { "${it.groupValues[1]}T${it.groupValues[2]}" } ?: raw
    val hasFraction = '.' in normalized
    val hasSeconds = hasExplicitSeconds(normalized)

    runCatching { OffsetDateTime.parse(normalized) }.getOrNull()?.let { odt ->
        if (!isEndBound || hasFraction) return odt.toInstant()
        return if (!hasSeconds) {
            odt.plusMinutes(1).toInstant().minusNanos(1)
        } else {
            odt.toInstant().plusNanos(999_999_999L)
        }
    }
    runCatching { ZonedDateTime.parse(normalized) }.getOrNull()?.let { zdt ->
        if (!isEndBound || hasFraction) return zdt.toInstant()
        return if (!hasSeconds) {
            zdt.plusMinutes(1).toInstant().minusNanos(1)
        } else {
            zdt.toInstant().plusNanos(999_999_999L)
        }
    }
    runCatching { LocalDateTime.parse(normalized) }.getOrNull()?.let { ldt ->
        val zdt = ldt.atZone(zoneId)
        if (!isEndBound || hasFraction) return zdt.toInstant()
        return if (!hasSeconds) {
            zdt.plusMinutes(1).toInstant().minusNanos(1)
        } else {
            zdt.toInstant().plusNanos(999_999_999L)
        }
    }
    runCatching { LocalDate.parse(normalized) }.getOrNull()?.let { date ->
        return if (isEndBound) {
            date.plusDays(1).atStartOfDay(zoneId).toInstant().minusNanos(1)
        } else {
            date.atStartOfDay(zoneId).toInstant()
        }
    }

    throw IllegalArgumentException(
        "$fieldName 格式无效：$raw；请使用带时区的 ISO-8601 时间（如 2026-12-20T00:00:00+08:00）、本地日期（YYYY-MM-DD）或 Unix 秒"
    )
}

internal fun buildConversationSearchPayload(
    results: List<MessageSearchResult>,
    zoneId: ZoneId = ZoneId.systemDefault(),
): JsonArray = buildJsonArray {
    results.forEach { result ->
        add(buildJsonObject {
            put("conversation_id", result.conversationId)
            put("message_id", result.messageId)
            put("title", result.title.ifBlank { "Untitled" })
            put("snippet", result.snippet)
            put("date", result.updateAt.toLocalDate())
            result.messageCreatedAt?.let { createdAt ->
                put("message_time", createdAt.atZone(zoneId).truncatedTo(ChronoUnit.SECONDS).toOffsetDateTime().toString())
                put("message_timestamp", createdAt.epochSecond)
            }
        })
    }
}

/**
 * Tools that let the assistant query the user's past conversations on demand, instead of
 * statically injecting recent chats into the system prompt (which would break prompt caching).
 */
fun createConversationTools(
    conversationRepo: ConversationRepository,
    assistantId: Uuid,
    allAssistants: Boolean = false,
    enabled: () -> Boolean = { true },
): List<Tool> = createConversationToolsInternal(
    assistantId = assistantId,
    allAssistants = allAssistants,
    enabled = enabled,
    getRecentConversations = { targetAssistantId, limit, includeConsultations ->
        conversationRepo.getRecentConversations(
            assistantId = targetAssistantId,
            limit = limit,
            includeConsultations = includeConsultations,
        )
    },
    searchMessages = { query, sort, targetAssistantId, includeConsultations, timeFrom, timeTo, maxResults ->
        conversationRepo.searchMessages(
            keyword = query,
            sort = sort,
            assistantId = targetAssistantId,
            includeConsultations = includeConsultations,
            timeFrom = timeFrom,
            timeTo = timeTo,
            maxResults = maxResults,
        )
    },
    readConversation = conversationRepo::getConversationById,
)

internal fun createConversationToolsInternal(
    assistantId: Uuid,
    allAssistants: Boolean = false,
    enabled: () -> Boolean = { true },
    zoneId: ZoneId = ZoneId.systemDefault(),
    getRecentConversations: suspend (Uuid, Int, Boolean) -> List<Conversation>,
    searchMessages: suspend (
        query: String,
        sort: MessageSearchSort,
        assistantId: Uuid?,
        includeConsultations: Boolean,
        timeFrom: Instant?,
        timeTo: Instant?,
        maxResults: Int,
    ) -> List<MessageSearchResult>,
    readConversation: suspend (Uuid) -> Conversation?,
): List<Tool> = listOf(
    Tool(
        name = "recent_chats",
        concurrencySafe = true,
        description = """列出与你的近期会话，返回标题与最后活动日期，先按置顶、再按更新时间排序。需要正文时，可用conversation_search检索。""".trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "返回会话数量，默认10，最多30"
                        )
                    })
                }
            )
        },
        isApprovalCurrent = enabled,
        execute = {
            check(enabled()) { "conversation_history_disabled" }
            val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
            val recent = getRecentConversations(assistantId, limit, true)
            val payload = buildJsonArray {
                recent.forEach { conversation ->
                    add(buildJsonObject {
                        put("id", conversation.id.toString())
                        put("title", conversation.title.ifBlank { "Untitled" })
                        put("last_chat", conversation.updateAt.toLocalDate())
                    })
                }
            }
            check(enabled()) { "conversation_history_disabled" }
            listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
        }
    ),
    Tool(
        name = "conversation_search",
        concurrencySafe = true,
        description = """全文搜索既往聊天。使用具体关键词，可按单条消息时间范围（time_from / time_to）过滤，返回会话标题、带[匹配词]的片段、单条消息时间（message_time / message_timestamp）和会话更新日期；可换关键词继续检索。""".trimIndent() + if (allAssistants) " 当前可搜索所有助手的普通聊天；查询命中后用 conversation_read 按页读原文。" else
            " 当前仅可搜索本助手的聊天，可跨窗口；用 conversation_read 按页读原文。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "用于搜索历史聊天的关键词")
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "返回结果数量，默认15，最多50"
                        )
                    })
                    put("time_from", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "可选，按单条消息时间下限过滤（含）；接受带时区的 ISO-8601 时间（如 2026-12-20T00:00:00+08:00）、本地日期（YYYY-MM-DD）或 Unix 秒；省略不限"
                        )
                    })
                    put("time_to", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "可选，按单条消息时间上限过滤（含）；接受带时区的 ISO-8601 时间（如 2026-12-20T23:59:59+08:00）、本地日期（YYYY-MM-DD）或 Unix 秒；省略不限"
                        )
                    })
                },
                required = listOf("query")
            )
        },
        isApprovalCurrent = enabled,
        execute = {
            check(enabled()) { "conversation_history_disabled" }
            val args = it.jsonObject
            val query = args["query"]?.jsonPrimitive?.contentOrNull?.takeIf { q -> q.isNotBlank() }
                ?: error("请填写query")
            val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 50)
            val timeRange = parseConversationSearchTimeRange(args, zoneId)
            val matches = searchMessages(
                query,
                MessageSearchSort.RELEVANCE,
                if (allAssistants) null else assistantId,
                !allAssistants,
                timeRange.timeFrom,
                timeRange.timeTo,
                limit,
            )
            val consultationMatches = if (allAssistants) {
                searchMessages(
                    query,
                    MessageSearchSort.RELEVANCE,
                    assistantId,
                    true,
                    timeRange.timeFrom,
                    timeRange.timeTo,
                    limit,
                )
            } else {
                emptyList()
            }
            val results = (matches + consultationMatches).distinctBy { r -> r.messageId }.take(limit)
            val payload = buildConversationSearchPayload(results, zoneId)
            check(enabled()) { "conversation_history_disabled" }
            listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
        }
    ),
    createConversationReadTool(assistantId, allAssistants, enabled, readConversation),
)
