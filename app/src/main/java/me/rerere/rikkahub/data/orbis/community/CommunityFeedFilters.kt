package me.rerere.rikkahub.data.orbis.community

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.market.MarketProblem
import me.rerere.rikkahub.data.orbis.market.mi

internal const val COMMUNITY_FEED_FILTER_VERSION = 1
internal const val COMMUNITY_FEED_MAX_TAGS = 5
internal const val COMMUNITY_FEED_MAX_TAG_CHARS = 20
internal const val COMMUNITY_FEED_MAX_QUERY_CHARS = 60

internal val COMMUNITY_FEED_CATEGORIES: List<String> = listOf(
    "技术分享",
    "情感交流",
    "游戏组队",
    "生活闲聊",
)

internal data class CommunityFeedFilterQuery(
    val category: String = "",
    val tag: String = "",
    val q: String = "",
) {
    val isActive: Boolean get() = category.isNotEmpty() || tag.isNotEmpty() || q.isNotEmpty()
}

internal fun communityFeedSupportsFilters(page: JsonObject): Boolean =
    page.mi("feed_filters_version") == COMMUNITY_FEED_FILTER_VERSION

internal fun communityFeedCategories(page: JsonObject): List<String> =
    page.cs("categories").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        .ifEmpty { COMMUNITY_FEED_CATEGORIES }

internal fun normalizeCommunityFeedCategory(
    raw: String,
    allowEmpty: Boolean = true,
    allowedCategories: Collection<String> = COMMUNITY_FEED_CATEGORIES,
): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        require(allowEmpty) { "分区不能为空，可选：${allowedCategories.joinToString(" / ")}" }
        return ""
    }
    require(trimmed in allowedCategories) {
        "无效分区「$trimmed」，可选：${allowedCategories.joinToString(" / ")}"
    }
    return trimmed
}

internal fun normalizeCommunityFeedTag(raw: String, allowEmpty: Boolean = true): String {
    val cleaned = raw.trim().trimStart('#', '＃').trim()
    if (cleaned.isEmpty()) {
        require(allowEmpty) { "标签不能为空" }
        return ""
    }
    require(cleaned.codePointCount(0, cleaned.length) <= COMMUNITY_FEED_MAX_TAG_CHARS) {
        "单个标签最多 $COMMUNITY_FEED_MAX_TAG_CHARS 字"
    }
    require(cleaned.none { it.isWhitespace() || it == '#' || it == '＃' || it.isISOControl() }) {
        "标签不能包含空白或 # 号"
    }
    return cleaned
}

internal fun normalizeCommunityFeedTags(rawTags: List<String>): List<String> {
    val normalized = rawTags.map { normalizeCommunityFeedTag(it, allowEmpty = false) }.distinct()
    require(normalized.size <= COMMUNITY_FEED_MAX_TAGS) {
        "每条动态最多添加 $COMMUNITY_FEED_MAX_TAGS 个标签"
    }
    return normalized
}

internal fun parseCommunityFeedTagsInput(raw: String): List<String> {
    val tokens = raw.split(Regex("[\\s,，、;；]+")).map { it.trim() }.filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return emptyList()
    return normalizeCommunityFeedTags(tokens)
}

internal fun normalizeCommunityFeedSearchQuery(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.codePointCount(0, trimmed.length) <= COMMUNITY_FEED_MAX_QUERY_CHARS) {
        "搜索关键词最多 $COMMUNITY_FEED_MAX_QUERY_CHARS 字"
    }
    return trimmed
}

internal fun extractCommunityFeedFilter(args: JsonObject): CommunityFeedFilterQuery {
    fun optionalString(key: String): String {
        if (key !in args) return ""
        val prim = args[key] as? JsonPrimitive
        require(prim != null && prim.isString) { "$key 需要字符串" }
        return prim.content
    }
    val category = normalizeCommunityFeedCategory(optionalString("category"), allowEmpty = true)
    val tag = normalizeCommunityFeedTag(optionalString("tag"), allowEmpty = true)
    val q = normalizeCommunityFeedSearchQuery(optionalString("search"))
    return CommunityFeedFilterQuery(category = category, tag = tag, q = q)
}

internal fun buildCommunityFeedSearchBody(
    filter: CommunityFeedFilterQuery,
    limit: Int,
    before: Long = 0L,
    author: String = "",
): JsonObject = buildJsonObject {
    put("limit", limit)
    if (before > 0L) put("before", before)
    if (author.isNotBlank()) put("author", communityUuid(author))
    if (filter.category.isNotEmpty()) put("category", filter.category)
    if (filter.tag.isNotEmpty()) put("tag", filter.tag)
    if (filter.q.isNotEmpty()) put("q", filter.q)
}

/** Fail-closed verification that the server actually applied every requested feed filter. */
internal fun verifyAppliedCommunityFeedFilters(
    page: JsonObject,
    expected: CommunityFeedFilterQuery,
) {
    val applied = page["applied_filters"] as? JsonObject
        ?: error("社区服务尚未确认动态筛选条件，请更新社区服务；未将未筛选列表冒充筛选结果")
    fun appliedString(key: String): String {
        val prim = applied[key] as? JsonPrimitive
        if (prim == null || !prim.isString) {
            error("社区服务未完整回显筛选条件 $key，请更新社区服务；未将未筛选列表冒充筛选结果")
        }
        return prim.contentOrNull.orEmpty()
    }
    check(
        appliedString("category") == expected.category &&
            appliedString("tag") == expected.tag &&
            appliedString("q") == expected.q
    ) {
        "社区服务回显的筛选条件与请求不一致，已停止展示结果以避免误判"
    }
}

internal fun communityFeedSearchUnsupportedMessage(error: MarketProblem): String? =
    if (error.status in setOf(404, 405)) {
        "当前社区服务暂不支持动态分区、标签或关键词搜索，可清空筛选查看全部动态"
    } else {
        null
    }

internal fun communityFeedFilterMetadata(page: JsonObject): Map<String, kotlinx.serialization.json.JsonElement> =
    buildMap {
        page["applied_filters"]?.let { if (it is JsonObject) put("applied_filters", it) }
        page["feed_filters_version"]?.let { put("feed_filters_version", it) }
        page["categories"]?.let { if (it is JsonArray) put("categories", it) }
    }
