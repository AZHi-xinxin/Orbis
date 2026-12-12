package me.rerere.rikkahub.ui.pages.extensions

import me.rerere.rikkahub.data.model.PromptInjection
import kotlin.uuid.Uuid

internal enum class LorebookEntryStatusFilter {
    ALL,
    ENABLED,
    DISABLED,
}

internal data class LorebookEntryGroup(
    val prefix: String?,
    val entries: List<PromptInjection.RegexInjection>,
) {
    val totalCount: Int get() = entries.size
    val enabledCount: Int get() = entries.count { it.enabled }
    val allEnabled: Boolean get() = entries.isNotEmpty() && entries.all { it.enabled }
    val groupKey: String get() = prefix?.let { "prefix:$it" } ?: "ungrouped"
}

private val BRACKET_PREFIX_PATTERNS = listOf(
    '[' to ']',
    '【' to '】',
    '(' to ')',
    '（' to '）',
)

private val SEPARATOR_CHARS = charArrayOf('-', '—', '–', '_', '/', ':', '：', '·', '|', '｜')
private const val MAX_PREFIX_LENGTH = 24

/**
 * Extracts a logical grouping prefix from an entry name, supporting bracketed prefixes
 * (e.g. `[人物] 名字`, `【设定】世界观`) and separator prefixes (e.g. `设定-魔法`, `角色/主角`).
 * Returns `null` when no clear prefix is present.
 */
internal fun extractLorebookEntryPrefix(name: String): String? {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return null

    for ((open, close) in BRACKET_PREFIX_PATTERNS) {
        if (trimmed.startsWith(open)) {
            val closeIdx = trimmed.indexOf(close, startIndex = 1)
            if (closeIdx > 1) {
                val prefix = trimmed.substring(1, closeIdx).trim()
                val rest = trimmed.substring(closeIdx + 1).trim()
                if (prefix.isNotEmpty() && prefix.length <= MAX_PREFIX_LENGTH && rest.isNotEmpty()) {
                    return prefix
                }
            }
            return null
        }
    }

    val sepIdx = trimmed.indexOfAny(SEPARATOR_CHARS)
    if (sepIdx > 0) {
        val prefix = trimmed.substring(0, sepIdx).trim()
        val rest = trimmed.substring(sepIdx + 1).trim()
        if (prefix.isNotEmpty() && prefix.length <= MAX_PREFIX_LENGTH && rest.isNotEmpty()) {
            return prefix
        }
    }
    return null
}

internal fun filterLorebookEntries(
    entries: List<PromptInjection.RegexInjection>,
    query: String,
    statusFilter: LorebookEntryStatusFilter = LorebookEntryStatusFilter.ALL,
): List<PromptInjection.RegexInjection> {
    val trimmedQuery = query.trim()
    return entries.filter { entry ->
        val statusOk = when (statusFilter) {
            LorebookEntryStatusFilter.ALL -> true
            LorebookEntryStatusFilter.ENABLED -> entry.enabled
            LorebookEntryStatusFilter.DISABLED -> !entry.enabled
        }
        if (!statusOk) return@filter false
        if (trimmedQuery.isEmpty()) return@filter true
        entry.name.contains(trimmedQuery, ignoreCase = true) ||
            entry.keywords.any { it.contains(trimmedQuery, ignoreCase = true) } ||
            entry.content.contains(trimmedQuery, ignoreCase = true)
    }
}

internal fun groupLorebookEntriesByPrefix(
    entries: List<PromptInjection.RegexInjection>,
): List<LorebookEntryGroup> {
    if (entries.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<PromptInjection.RegexInjection>>()
    val ungrouped = mutableListOf<PromptInjection.RegexInjection>()
    entries.forEach { entry ->
        val prefix = extractLorebookEntryPrefix(entry.name)
        if (prefix != null) {
            grouped.getOrPut(prefix) { mutableListOf() }.add(entry)
        } else {
            ungrouped.add(entry)
        }
    }
    val result = grouped.map { (prefix, list) -> LorebookEntryGroup(prefix = prefix, entries = list) }.toMutableList()
    if (ungrouped.isNotEmpty()) {
        result.add(LorebookEntryGroup(prefix = null, entries = ungrouped))
    }
    return result
}

internal fun distinctLorebookPrefixes(entries: List<PromptInjection.RegexInjection>): List<String> {
    val seen = LinkedHashSet<String>()
    entries.forEach { entry ->
        extractLorebookEntryPrefix(entry.name)?.let(seen::add)
    }
    return seen.toList()
}

internal fun toggleLorebookEntryEnabled(
    entries: List<PromptInjection.RegexInjection>,
    entryId: Uuid,
    enabled: Boolean,
): List<PromptInjection.RegexInjection> = entries.map { entry ->
    if (entry.id == entryId) entry.copy(enabled = enabled) else entry
}

internal fun setLorebookEntriesEnabled(
    entries: List<PromptInjection.RegexInjection>,
    targetIds: Set<Uuid>,
    enabled: Boolean,
): List<PromptInjection.RegexInjection> {
    if (targetIds.isEmpty()) return entries
    return entries.map { entry ->
        if (entry.id in targetIds) entry.copy(enabled = enabled) else entry
    }
}

internal fun setLorebookEntriesEnabledByPrefix(
    entries: List<PromptInjection.RegexInjection>,
    prefix: String?,
    enabled: Boolean,
): List<PromptInjection.RegexInjection> = entries.map { entry ->
    if (extractLorebookEntryPrefix(entry.name) == prefix) entry.copy(enabled = enabled) else entry
}

internal fun selectLorebookEntryIdsByPrefix(
    entries: List<PromptInjection.RegexInjection>,
    prefix: String?,
): Set<Uuid> = entries.asSequence()
    .filter { extractLorebookEntryPrefix(it.name) == prefix }
    .map { it.id }
    .toSet()
