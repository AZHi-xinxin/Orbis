package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.matchesMcpModelName

internal const val DISCOVERY_TOOL = "orbis_tool_discover"
internal const val TASK_TOOL = "orbis_task"
private const val DISCOVERY_BATCH_NAMES_MAX = 10
private const val DISCOVERY_INCLUDE_SCHEMA_MAX = 8
private val DISCOVERY_MULTI_NAME_SEP_REGEX = Regex("""[,，、;\s]""")

private class DiscoveryArgException(
    val code: String,
    val hint: String,
    val unknownKeys: List<String> = emptyList(),
    val allowedKeys: List<String> = emptyList(),
) : IllegalArgumentException(hint)

internal fun agentReply(value: JsonObject) = listOf(UIMessagePart.Text(value.toString()))
internal fun agentString(args: JsonObject, key: String, fallback: String = ""): String =
    if (key !in args) fallback else (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("invalid_parameters")
internal fun agentProperty(type: String, description: String) = buildJsonObject { put("type", type); put("description", description) }

/** Read only the actual selected catalogue, including MCP. Never invoke a tool while discovering it. */
internal fun discoveryTool(catalog: () -> List<Tool>): Tool =
    discoveryTool(catalog = catalog, deferredNames = { emptySet() }, discoveryStore = null)

internal fun discoveryTool(
    catalog: () -> List<Tool>,
    deferredNames: () -> Set<String>,
    discoveryStore: OrbisToolDiscoveryStore? = null,
) = Tool(
    name = DISCOVERY_TOOL,
    concurrencySafe = true,
    description = "查询本轮已选工具（含已按需收纳的工具）。支持 query 按名称/用途/自定义别名搜索、category 按中文分类筛选、name 查单个完整参数、names 批量查1–10个已知工具完整参数、include_schema=true 在命中≤8个时直接带回完整参数、recent=true 按需查本助手最近成功调用的工具路径（仅键名不含值）、alias_action=list/set/remove 维护本助手工具别名（不影响前缀缓存）。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("query", agentProperty("string", "用途关键词、工具名或自定义别名，多个词用空白分隔、匹配任一个，最多80字；省略列出当前目录与分类"))
        put("name", agentProperty("string", "查单个工具完整schema时填写精确工具名（查多个请改用 names 数组）"))
        put("names", buildJsonObject {
            put("type", "array")
            put("maxItems", DISCOVERY_BATCH_NAMES_MAX)
            put("items", buildJsonObject { put("type", "string") })
            put("description", "批量查询1–10个已知工具的完整参数schema；个别不存在时单独标错，不影响其余返回")
        })
        put("category", agentProperty("string", "可选中文分类筛选（如外观与互动、日程与生活、工作区与文件、MCP等，最多40字）"))
        put("include_schema", agentProperty("boolean", "可选：query/category/recent 命中不超过8个时设为true一次带回完整参数，免逐个再查"))
        put("recent", agentProperty("boolean", "true 时按需返回本助手最近成功调用过的常用工具路径（仅当前可用工具与参数键名，不含敏感值）"))
        put("alias_action", buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(listOf("list", "set", "remove").map(::JsonPrimitive)))
            put("description", "维护本助手工具检索别名：list 列出已有别名，set 保存 alias_tool+aliases，remove 清除 alias_tool 的别名")
        })
        put("alias_tool", agentProperty("string", "仅 alias_action=set/remove：目标工具名"))
        put("aliases", buildJsonObject {
            put("type", "array")
            put("maxItems", ORBIS_TOOL_ALIAS_MAX_PER_TOOL)
            put("items", buildJsonObject { put("type", "string") })
            put("description", "仅 alias_action=set：1–8个简短中文/英文检索关键词，每个1–24字")
        })
        put("offset", agentProperty("integer", "搜索分页，默认0，每页10条"))
    }) },
    execute = exec@{ input ->
        try {
            val rawArgs = input as? JsonObject
                ?: throw DiscoveryArgException("invalid_parameters", "orbis_tool_discover 需要传入 JSON 对象。")
            val allowedKeys = setOf("query", "name", "names", "category", "include_schema", "recent", "alias_action", "alias_tool", "aliases", "offset")
            val unknownKeys = rawArgs.keys.filterNot { it in allowedKeys }.sorted()
            if (unknownKeys.isNotEmpty()) {
                throw DiscoveryArgException(
                    code = "invalid_parameters",
                    hint = "orbis_tool_discover 不支持参数: ${unknownKeys.joinToString(", ")}。可用参数: ${allowedKeys.sorted().joinToString(", ")}。",
                    unknownKeys = unknownKeys,
                    allowedKeys = allowedKeys.sorted(),
                )
            }
            val args = JsonObject(rawArgs.filterValues { it !is JsonNull })
            val query = agentString(args, "query")
            if (query.length > 80) throw DiscoveryArgException("invalid_parameters", "query 最多 80 字。")
            val name = agentString(args, "name").trim()
            if (name.length > 200) throw DiscoveryArgException("invalid_parameters", "name 最多 200 字。")
            if (name.isNotEmpty() && DISCOVERY_MULTI_NAME_SEP_REGEX.containsMatchIn(name)) {
                throw DiscoveryArgException(
                    code = "use_names_for_batch",
                    hint = "name 仅支持单个精确工具名；如需一次查询多个工具的完整参数，请改用 names 数组（最多 $DISCOVERY_BATCH_NAMES_MAX 个）。",
                )
            }
            val requestedNames: List<String> = if ("names" !in args) emptyList() else {
                val arr = args["names"] as? JsonArray
                    ?: throw DiscoveryArgException("invalid_parameters", "names 须为包含 1–$DISCOVERY_BATCH_NAMES_MAX 个工具名字符串的数组。")
                if (arr.size !in 1..DISCOVERY_BATCH_NAMES_MAX) {
                    throw DiscoveryArgException("invalid_parameters", "names 数组需包含 1–$DISCOVERY_BATCH_NAMES_MAX 个工具名（当前 ${arr.size} 个）。")
                }
                arr.map { elem ->
                    val p = elem as? JsonPrimitive
                    if (p == null || !p.isString) {
                        throw DiscoveryArgException("invalid_parameters", "names 数组内每项都必须是工具名字符串。")
                    }
                    val trimmed = p.content.trim()
                    if (trimmed.length !in 1..200) {
                        throw DiscoveryArgException("invalid_parameters", "names 内工具名不能为空且最多 200 字。")
                    }
                    trimmed
                }.distinct()
            }
            val categoryFilter = agentString(args, "category").trim()
            if (categoryFilter.length > 40) throw DiscoveryArgException("invalid_parameters", "category 最多 40 字。")
            val includeSchema = if ("include_schema" !in args) false else {
                val p = args["include_schema"] as? JsonPrimitive
                if (p == null || p.isString) throw DiscoveryArgException("invalid_parameters", "include_schema 须为布尔值 true/false。")
                p.booleanOrNull ?: throw DiscoveryArgException("invalid_parameters", "include_schema 须为布尔值 true/false。")
            }
            val recentOnly = if ("recent" !in args) false else {
                val p = args["recent"] as? JsonPrimitive
                if (p == null || p.isString) throw DiscoveryArgException("invalid_parameters", "recent 须为布尔值 true/false。")
                p.booleanOrNull ?: throw DiscoveryArgException("invalid_parameters", "recent 须为布尔值 true/false。")
            }
            val aliasAction = agentString(args, "alias_action").trim()
            if (aliasAction.isNotEmpty()) {
                if (aliasAction !in setOf("list", "set", "remove")) {
                    throw DiscoveryArgException("invalid_parameters", "alias_action 仅支持 list、set 或 remove。")
                }
                if (recentOnly || name.isNotEmpty() || requestedNames.isNotEmpty()) {
                    throw DiscoveryArgException("invalid_parameters", "alias_action 不能与 name、names 或 recent 同时使用。")
                }
            }
            if (requestedNames.isNotEmpty() && (name.isNotEmpty() || recentOnly)) {
                throw DiscoveryArgException("invalid_parameters", "names 批量查询不能与 name 或 recent=true 同时使用。")
            }
            val offset = if ("offset" !in args) 0 else args["offset"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull
                ?: throw DiscoveryArgException("invalid_parameters", "offset 须为 0–10000 的整数。")
            if (offset !in 0..10000) throw DiscoveryArgException("invalid_parameters", "offset 须在 0–10000 之间。")

            val all = catalog().filter { it.isSelected() }.distinctBy { it.name }.sortedBy { it.name }
            val deferred = deferredNames()

            // Mode 1: AI-maintained per-assistant tool retrieval aliases (zero prefix-cache impact).
            if (aliasAction.isNotEmpty()) {
                val store = discoveryStore ?: return@exec agentReply(buildJsonObject {
                    put("ok", false)
                    put("code", "alias_store_unavailable")
                    put("message", "当前轮次未启用本助手工具别名存储。")
                })
                return@exec when (aliasAction) {
                    "list" -> {
                        val byName = all.associateBy { it.name }
                        val allAliasEntries = store.allAliases()
                        agentReply(buildJsonObject {
                            put("ok", true)
                            put("mode", "alias_list")
                            put("count", allAliasEntries.size)
                            put("limit", ORBIS_TOOL_ALIAS_MAX_TOOLS)
                            put("cache_impact", "none")
                            put("aliases", buildJsonArray {
                                for ((toolKey, kws) in allAliasEntries) {
                                    val liveTool = byName[toolKey] ?: all.firstOrNull { it.matchesMcpModelName(toolKey) }
                                    add(buildJsonObject {
                                        put("tool", toolKey)
                                        put("category", liveTool?.let(::orbisToolCategory) ?: orbisToolCategoryByName(toolKey))
                                        put("in_current_catalog", liveTool != null)
                                        put("keywords", JsonArray(kws.map(::JsonPrimitive)))
                                    })
                                }
                            })
                        })
                    }
                    "set" -> {
                        val requestedTool = agentString(args, "alias_tool").trim()
                        require(requestedTool.length in 1..200)
                        val target = all.firstOrNull { it.matchesMcpModelName(requestedTool) || it.name == requestedTool }
                            ?: return@exec agentReply(buildJsonObject {
                                put("ok", false)
                                put("code", "tool_not_in_current_catalog")
                                put("tool", requestedTool)
                                put("message", "当前助手目录未找到工具「$requestedTool」，请先确认精确工具名。")
                            })
                        val rawList = args["aliases"] as? JsonArray ?: error("invalid_parameters")
                        require(rawList.size in 1..ORBIS_TOOL_ALIAS_MAX_PER_TOOL)
                        val keywords = rawList.map { elem ->
                            val p = elem as? JsonPrimitive ?: error("invalid_parameters")
                            require(p.isString)
                            val kw = p.content.filterNot(Char::isISOControl).trim()
                            require(kw.length in 1..ORBIS_TOOL_ALIAS_MAX_LENGTH)
                            kw
                        }.distinct()
                        val saved = try {
                            store.setAliases(target.name, keywords)
                        } catch (limit: IllegalStateException) {
                            if (limit.message == "alias_limit_exceeded") {
                                return@exec agentReply(buildJsonObject {
                                    put("ok", false)
                                    put("code", "alias_limit_exceeded")
                                    put("limit", ORBIS_TOOL_ALIAS_MAX_TOOLS)
                                    put("message", "本助手最多为 $ORBIS_TOOL_ALIAS_MAX_TOOLS 个工具保存自定义别名，请先 remove 不再需要的旧别名。")
                                })
                            }
                            throw limit
                        }
                        agentReply(buildJsonObject {
                            put("ok", true)
                            put("mode", "alias_set")
                            put("saved", true)
                            put("tool", target.name)
                            put("category", orbisToolCategory(target))
                            put("aliases", JsonArray(saved.map(::JsonPrimitive)))
                            put("cache_impact", "none")
                            put("note", "已保存本助手专属检索别名；仅影响 orbis_tool_discover 检索，不改前缀缓存。")
                        })
                    }
                    else -> {
                        val requestedTool = agentString(args, "alias_tool").trim()
                        require(requestedTool.length in 1..200)
                        val target = all.firstOrNull { it.matchesMcpModelName(requestedTool) || it.name == requestedTool }
                        val removed = store.removeAliases(target?.name ?: requestedTool, alternateName = requestedTool)
                        agentReply(buildJsonObject {
                            put("ok", true)
                            put("mode", "alias_remove")
                            put("removed", removed)
                            put("tool", target?.name ?: requestedTool)
                            put("cache_impact", "none")
                        })
                    }
                }
            }

            // Mode 1b: Batch exact-name full schema lookup (1..10 authorized tools in one call).
            if (requestedNames.isNotEmpty()) {
                val resolved = mutableListOf<Pair<String, Tool>>()
                val missing = mutableListOf<String>()
                for (req in requestedNames) {
                    val liveTool = all.firstOrNull { it.matchesMcpModelName(req) || it.name == req }
                    if (liveTool != null) resolved += req to liveTool else missing += req
                }
                return@exec agentReply(buildJsonObject {
                    put("ok", resolved.isNotEmpty())
                    put("match_mode", "batch_names")
                    put("requested", requestedNames.size)
                    put("matches", resolved.size)
                    put("registered", all.size)
                    if (deferred.isNotEmpty()) put("deferred_count", deferred.size)
                    if (resolved.isEmpty()) put("code", "tool_not_in_current_catalog")
                    put("source", "current_host_function_catalog")
                    put("remote_health_checked", false)
                    put("tools", buildJsonArray {
                        for ((_, tool) in resolved) {
                            val customAliases = discoveryStore?.aliasesFor(tool).orEmpty()
                            add(buildJsonObject {
                                put("name", tool.name)
                                put("category", orbisToolCategory(tool))
                                if (customAliases.isNotEmpty()) {
                                    put("aliases", JsonArray(customAliases.map(::JsonPrimitive)))
                                }
                                put("description", tool.description.take(8000))
                                put("host_checks_current", tool.isApprovalCurrent())
                                put("execution_approval", "evaluated_with_arguments_when_called")
                                if (deferred.isNotEmpty()) {
                                    put("invoke_via", if (tool.name in deferred) DEFERRED_CALL_TOOL else "direct")
                                }
                                putDiscoveryParameters(tool, detail = true)
                            })
                        }
                    })
                    if (missing.isNotEmpty()) {
                        put("not_found", buildJsonArray {
                            for (miss in missing) {
                                add(buildJsonObject {
                                    put("name", miss)
                                    put("code", "tool_not_in_current_catalog")
                                    put("message", "当前助手目录未找到工具「$miss」，可改用 query 按用途搜索。")
                                })
                            }
                        })
                    }
                })
            }

            // Mode 2: On-demand recently succeeded tool paths (keys only, strictly filtered to current catalog).
            if (recentOnly) {
                val byName = all.associateBy { it.name }
                val trimmedQ = query.trim()
                val recentList = discoveryStore?.recentSuccesses(15).orEmpty().mapNotNull { rec ->
                    val liveTool = byName[rec.toolName] ?: return@mapNotNull null
                    val cat = orbisToolCategory(liveTool)
                    if (categoryFilter.isNotEmpty() && !cat.contains(categoryFilter, ignoreCase = true)) return@mapNotNull null
                    val aliases = discoveryStore?.aliasesFor(liveTool).orEmpty()
                    if (trimmedQ.isNotEmpty()) {
                        val remark = orbisLocalToolRemark(liveTool.name).orEmpty()
                        val matchesQ = liveTool.name.contains(trimmedQ, ignoreCase = true) ||
                            cat.contains(trimmedQ, ignoreCase = true) ||
                            remark.contains(trimmedQ, ignoreCase = true) ||
                            aliases.any { it.contains(trimmedQ, ignoreCase = true) } ||
                            liveTool.description.contains(trimmedQ, ignoreCase = true)
                        if (!matchesQ) return@mapNotNull null
                    }
                    Triple(rec, liveTool, aliases)
                }
                return@exec agentReply(buildJsonObject {
                    put("ok", true)
                    put("mode", "recent_successes")
                    put("count", recentList.size)
                    put("registered", all.size)
                    put("cache_impact", "none")
                    put("recent_tools", buildJsonArray {
                        recentList.forEachIndexed { idx, (rec, liveTool, aliases) ->
                            add(buildJsonObject {
                                put("name", liveTool.name)
                                put("category", orbisToolCategory(liveTool))
                                orbisLocalToolRemark(liveTool.name)?.let { put("remark", it) }
                                if (aliases.isNotEmpty()) put("aliases", JsonArray(aliases.map(::JsonPrimitive)))
                                if (deferred.isNotEmpty()) {
                                    put("invoke_via", if (liveTool.name in deferred) DEFERRED_CALL_TOOL else "direct")
                                }
                                put("arg_keys", JsonArray(rec.argKeys.map(::JsonPrimitive)))
                                put("success_count", rec.successCount)
                                put("last_ok_at_ms", rec.lastOkAtMs)
                                if (includeSchema && idx < DISCOVERY_INCLUDE_SCHEMA_MAX) {
                                    putDiscoveryParameters(liveTool, detail = true)
                                }
                            })
                        }
                    })
                    put("note", "仅记录工具名、分类与参数键名（绝不保存参数值）；按需查询，不影响前缀缓存。")
                })
            }

            val trimmedQuery = query.trim()
            val terms = trimmedQuery.split(DISCOVERY_SPLIT_REGEX).filter { it.isNotEmpty() }.distinct()
            val expandedSynonymTerms = expandDiscoverySynonyms(terms)
            val exactQuery = trimmedQuery.takeIf { it.isNotEmpty() && terms.size == 1 }
            val queryCjkBigrams = terms.flatMap(::extractDiscoveryCjkBigrams).distinct()
            val indexedAll = all.map { tool ->
                val category = orbisToolCategory(tool)
                val remark = orbisLocalToolRemark(tool.name).orEmpty()
                val customAliases = discoveryStore?.aliasesFor(tool).orEmpty()
                val docDetails = me.rerere.rikkahub.data.ai.tools.orbisToolDocumentation[tool.name]?.details.orEmpty()
                val schemaText = extractSearchableSchemaText(tool)
                DiscoveryIndexedTool(
                    tool = tool,
                    category = category,
                    remark = remark,
                    customAliases = customAliases,
                    docDetails = docDetails,
                    schemaText = schemaText,
                )
            }
            val indexed = if (categoryFilter.isNotEmpty() && name.isEmpty()) {
                indexedAll.filter { it.category.contains(categoryFilter, ignoreCase = true) }
            } else {
                indexedAll
            }
            val matchedEntries: List<DiscoveryMatch> = when {
                name.isNotEmpty() -> indexedAll.filter { it.tool.matchesMcpModelName(name) }.map { DiscoveryMatch(it, Int.MAX_VALUE, emptyList()) }
                terms.isEmpty() -> indexed.map { DiscoveryMatch(it, 1, emptyList()) }
                else -> {
                    val primary = indexed.mapNotNull { entry ->
                        val exact = exactQuery != null && (
                            entry.tool.matchesMcpModelName(exactQuery) ||
                                entry.customAliases.any { it.equals(exactQuery, ignoreCase = true) }
                            )
                        if (exact) {
                            DiscoveryMatch(entry, Int.MAX_VALUE, listOf(exactQuery))
                        } else {
                            var termHits = 0
                            var fieldBonus = 0
                            val hitNeedles = mutableListOf<String>()
                            val missedCjkBigrams = linkedSetOf<String>()
                            for (term in terms) {
                                val bonus = entry.matchBonus(term)
                                if (bonus > 0) {
                                    termHits++
                                    fieldBonus += bonus
                                    hitNeedles += term
                                } else {
                                    missedCjkBigrams.addAll(extractDiscoveryCjkBigrams(term))
                                }
                            }
                            var synHits = 0
                            var synBonus = 0
                            for (syn in expandedSynonymTerms) {
                                val bonus = entry.matchBonus(syn)
                                if (bonus > 0) {
                                    synHits++
                                    synBonus += bonus
                                    if (syn !in hitNeedles) hitNeedles += syn
                                }
                            }
                            if (termHits == 0 && synHits == 0) {
                                null
                            } else {
                                val extraBigrams = missedCjkBigrams.filter { entry.containsAny(it) }
                                val bigramBoost = if (extraBigrams.size >= 2) extraBigrams.size * 25 else 0
                                if (extraBigrams.size >= 2) hitNeedles.addAll(extraBigrams)
                                val score = termHits * 100 + fieldBonus + synHits * 55 + synBonus / 2 + bigramBoost
                                DiscoveryMatch(entry, score, hitNeedles)
                            }
                        }
                    }.sortedByDescending { it.score }

                    if (primary.isNotEmpty() || queryCjkBigrams.size < 2) {
                        primary
                    } else {
                        indexed.mapNotNull { entry ->
                            val hitBigrams = queryCjkBigrams.filter { entry.containsAny(it) }
                            if (hitBigrams.size < 2) null
                            else {
                                val remarkHits = hitBigrams.count { entry.remark.contains(it, ignoreCase = true) }
                                val descHits = hitBigrams.count { entry.tool.description.contains(it, ignoreCase = true) }
                                DiscoveryMatch(entry, hitBigrams.size * 40 + remarkHits * 12 + descHits * 8, hitBigrams)
                            }
                        }.sortedByDescending { it.score }
                    }
                }
            }
            val found = matchedEntries.map { it.entry.tool }
            val narrow = name.isNotEmpty() || (terms.isNotEmpty() && found.size <= 3) ||
                (includeSchema && found.size in 1..DISCOVERY_INCLUDE_SCHEMA_MAX)
            agentReply(buildJsonObject {
                val missingExactName = name.isNotEmpty() && found.isEmpty()
                put("ok", !missingExactName); put("registered", all.size); put("matches", found.size)
                if (deferred.isNotEmpty()) put("deferred_count", deferred.size)
                if (missingExactName) put("code", "tool_not_in_current_catalog")
                if (includeSchema && !narrow && found.size > DISCOVERY_INCLUDE_SCHEMA_MAX) {
                    put("schema_omitted_reason", "命中 ${found.size} 个工具（超过单次带完整参数上限 $DISCOVERY_INCLUDE_SCHEMA_MAX），请缩小关键词/分类或改用 names 数组精准批量查询。")
                }
                put("match_mode", when {
                    name.isNotEmpty() -> "exact_name"
                    categoryFilter.isNotEmpty() && terms.isEmpty() -> "category"
                    categoryFilter.isNotEmpty() -> "category_and_keyword"
                    terms.isEmpty() -> "all"
                    else -> "any_keyword"
                })
                if (name.isNotEmpty()) put("name", name) else put("query_terms", JsonArray(terms.map(::JsonPrimitive)))
                if (categoryFilter.isNotEmpty()) put("category_filter", categoryFilter)
                put("source", "current_host_function_catalog"); put("remote_health_checked", false)
                if ((name.isEmpty() && terms.isEmpty() && categoryFilter.isEmpty()) ||
                    (categoryFilter.isNotEmpty() && found.isEmpty())
                ) {
                    val categoryCounts = indexedAll.groupBy { it.category }.toSortedMap()
                    put("categories", buildJsonArray {
                        for ((cat, entries) in categoryCounts) {
                            add(buildJsonObject {
                                put("category", cat)
                                put("total", entries.size)
                                if (deferred.isNotEmpty()) {
                                    put("folded", entries.count { it.tool.name in deferred })
                                }
                            })
                        }
                    })
                }
                put("tools", buildJsonArray {
                    for (match in matchedEntries.drop(offset).take(10)) {
                        val tool = match.entry.tool
                        val detail = narrow || (exactQuery != null && (
                            tool.matchesMcpModelName(exactQuery) ||
                                match.entry.customAliases.any { it.equals(exactQuery, ignoreCase = true) }
                            ))
                        val previewDesc = tool.description.take(if (detail) 8000 else 260)
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("category", match.entry.category)
                            if (match.entry.customAliases.isNotEmpty()) {
                                put("aliases", JsonArray(match.entry.customAliases.map(::JsonPrimitive)))
                            }
                            put("description", previewDesc)
                            if (!detail && match.hitNeedles.isNotEmpty()) {
                                val visiblePrefix = "${tool.name}\n${match.entry.category}\n${match.entry.customAliases.joinToString(" ")}\n$previewDesc"
                                val hiddenNeedles = match.hitNeedles.filterNot { visiblePrefix.contains(it, ignoreCase = true) }
                                if (hiddenNeedles.isNotEmpty()) {
                                    buildDiscoveryMatchedExcerpt(match.entry, hiddenNeedles)?.let { excerpt ->
                                        put("matched_excerpt", excerpt)
                                    }
                                }
                            }
                            put("host_checks_current", tool.isApprovalCurrent())
                            put("execution_approval", "evaluated_with_arguments_when_called")
                            if (deferred.isNotEmpty()) {
                                put("invoke_via", if (tool.name in deferred) DEFERRED_CALL_TOOL else "direct")
                            }
                            if (detail || deferred.isNotEmpty()) putDiscoveryParameters(tool, detail)
                        })
                    }
                })
                if (offset + 10 < found.size) put("next_offset", offset + 10)
                val nativeHints = if (name.isEmpty() && terms.isNotEmpty()) {
                    matchOrbisNativeCapabilities(
                        terms = terms,
                        expandedTerms = expandedSynonymTerms,
                        registeredToolNames = all.mapTo(hashSetOf()) { it.name },
                        matchedEmpty = found.isEmpty(),
                    )
                } else emptyList()
                if (nativeHints.isNotEmpty()) {
                    put("available_native_capabilities", buildJsonArray {
                        nativeHints.forEach { (cap, enabledNow) ->
                            add(buildJsonObject {
                                put("id", cap.id)
                                put("title", cap.title)
                                put("native_built_in", true)
                                put("enabled_this_turn", enabledNow)
                                put("tools", JsonArray(cap.representativeTools.map(::JsonPrimitive)))
                                put("summary", cap.summary)
                                put("offer_action", cap.offerActionHint)
                                put("how_to_enable", cap.howToEnable)
                            })
                        }
                    })
                }
                if (found.isEmpty()) put("if_missing", if (nativeHints.isNotEmpty()) {
                    "注意：available_native_capabilities 列出了 Orbis 原生自带能力（只是当前助手本轮还没开对应开关或可直接用卡片打开）！切勿说 Orbis 没有、切勿先让人类自己去菜单翻找或接外部 MCP，第一反应直接按 offer_action 调 orbis_offer_action 弹卡片给人类一键点开即可。"
                } else {
                    "凡能用 orbis_offer_action 弹卡的优先直接弹卡，不要先让人类自己去菜单翻找；可换更简短的用途关键词或按 category 浏览分类，用 orbis_help(topic=\"chapters\",query=关键词) 查功能入口，或用 orbis_offer_action(kind=\"portal\",destination_id=\"capability_atlas\") 把「Orbis 能力图鉴」直接调到前台给人类看。"
                })
            })
        } catch (e: CancellationException) { throw e }
        catch (argErr: DiscoveryArgException) {
            agentReply(buildJsonObject {
                put("ok", false)
                put("code", argErr.code)
                put("message", argErr.hint)
                if (argErr.unknownKeys.isNotEmpty()) {
                    put("unknown_keys", JsonArray(argErr.unknownKeys.map(::JsonPrimitive)))
                }
                if (argErr.allowedKeys.isNotEmpty()) {
                    put("allowed_keys", JsonArray(argErr.allowedKeys.map(::JsonPrimitive)))
                }
            })
        }
        catch (_: Exception) {
            agentReply(buildJsonObject {
                put("ok", false)
                put("code", "discovery_query_invalid_or_tool_unavailable")
                put("message", "工具查询参数无效或工具暂不可用；支持 query、category、name、names（1–10个数组）、include_schema、recent、alias_action、offset。")
            })
        }
    },
)

private fun JsonObjectBuilder.putDiscoveryParameters(tool: Tool, detail: Boolean) {
    val schema = try {
        tool.parameters()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        put("parameters_unavailable", true)
        return
    }
    if (detail) {
        schema?.let { put("parameters", Json.encodeToJsonElement(InputSchema.serializer(), it)) }
        return
    }
    // Keep a page of broad results compact even for large external schemas.
    val keys = (schema as? InputSchema.Obj)?.required.orEmpty()
    if (keys.size <= 16 && keys.sumOf { it.length } <= 256) {
        put("required", JsonArray(keys.map(::JsonPrimitive)))
    } else {
        put("parameters_lookup", "按 name 查完整参数")
    }
}

internal fun refreshDiscovery(
    tools: List<Tool>,
    discoveryStore: OrbisToolDiscoveryStore? = null,
): List<Tool> = refreshDiscovery(
    advertisedTools = tools,
    fullCatalog = tools,
    deferredNames = emptySet(),
    discoveryStore = discoveryStore,
)

internal fun refreshDiscovery(
    advertisedTools: List<Tool>,
    fullCatalog: List<Tool>,
    deferredNames: Set<String>,
    discoveryStore: OrbisToolDiscoveryStore? = null,
): List<Tool> = advertisedTools.map { original ->
    if (original.name != DISCOVERY_TOOL) original
    else original.copy(
        description = if (deferredNames.isEmpty()) original.description else
            "按用途、中文分类或自定义别名查工具。query 搜关键词，category 筛分类，name 查单个完整参数，names 批量查1–10个完整参数，include_schema=true 在命中≤8个时直接带完整参数，recent=true 查最近常用路径，alias_action 管别名。按 invoke_via 调用，direct 直接调用，$DEFERRED_CALL_TOOL 传 name 和 arguments。",
        execute = discoveryTool(
            catalog = { fullCatalog },
            deferredNames = { deferredNames },
            discoveryStore = discoveryStore,
        ).execute,
    )
}

internal fun taskTool(store: AgentTaskStore, conversation: String, enabled: () -> Boolean) =
    taskTool(store, conversation, enabled, HostUserAddress())

internal fun taskTool(store: AgentTaskStore, conversation: String, enabled: () -> Boolean, address: HostUserAddress) = Tool(
    name = TASK_TOOL,
    description = "持久任务卡：先list(offset分页)，read(id,receipt_offset)查看步骤与回执，再create(title,steps?,state?,summary?)或update(id,revision,steps,state,summary)。create只需title；省略steps时建立同标题的一步待办，提供steps时每步state须为pending（可省略）。create的state默认active，也可waiting/blocked；summary默认空。update的steps=[{title,state:pending/running/done}]，state=active/waiting/blocked/completed。最多20步。宿主记录工具回执。暂停/取消仅人类控制，恢复后先查记录。本窗口内读写。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("list","read","create","update").map(::JsonPrimitive))) })
        put("offset", agentProperty("integer", "list分页，默认0，每页10项"))
        put("receipt_offset", agentProperty("integer", "read回执分页，默认0，每页10条"))
        put("title", agentProperty("string", "任务标题，1–120字"))
        put("id", agentProperty("string", "list返回的任务id"))
        put("revision", agentProperty("integer", "最近读取的revision"))
        put("state", agentProperty("string", "create可省略，默认active，允许active/waiting/blocked；update必填，另可completed"))
        put("summary", agentProperty("string", "进展或受阻原因，最多1000字"))
        put("steps", buildJsonObject { put("type", "array"); put("maxItems", 20); put("items", buildJsonObject {
            put("type", "object"); put("properties", buildJsonObject {
                put("title", agentProperty("string", "步骤标题，1–200字")); put("state", agentProperty("string", "create只能pending或省略；update可pending/running/done"))
            }); put("required", JsonArray(listOf(JsonPrimitive("title"))))
        }) })
    }, listOf("action")) },
    isApprovalCurrent = enabled,
    execute = { input ->
        try {
            check(enabled()) { "task_disabled" }
            val rawArgs = input as? JsonObject ?: error("invalid_parameters")
            val action = agentString(rawArgs, "action")
            val schemaKeys = setOf("action", "offset", "receipt_offset", "id", "title", "revision", "state", "summary", "steps")
            val args = if (action in setOf("list", "read")) {
                JsonObject(rawArgs.filterNot { (k, v) -> k != "action" && k in schemaKeys && v is JsonNull })
            } else rawArgs
            val allowed = when (action) { "list" -> setOf("action","offset"); "read" -> setOf("action","id","receipt_offset"); "create" -> setOf("action","title","steps","state","summary")
                "update" -> setOf("action","id","revision","steps","state","summary"); else -> error("invalid_parameters") }
            require(args.keys.all { it in allowed }) { "task_unexpected_fields" }
            fun steps(): List<AgentStep> = try { Json.decodeFromJsonElement(args.getValue("steps")) }
                catch (_: Exception) { throw IllegalArgumentException("task_invalid_steps") }
            fun offset(field: String): Int = if (field !in args) 0 else
                (args[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.also { require(it in 0..100) }
                    ?: error("invalid_parameters")
            fun detail(task: AgentTask, receiptOffset: Int = maxOf(0,task.receipts.size - 5)): JsonObject = buildJsonObject {
                Json.encodeToJsonElement(task.copy(receipts = task.receipts.drop(receiptOffset).take(10))).jsonObject.forEach { (key,value) -> put(key,value) }
                put("receipt_count",task.receipts.size); put("receipt_offset",receiptOffset)
                if (receiptOffset + 10 < task.receipts.size) put("next_receipt_offset",receiptOffset + 10)
            }
            val result = when (action) {
                "list" -> {
                    val tasks = store.list().filter { it.conversation == conversation }.sortedByDescending { it.updatedAt }
                    val start = offset("offset")
                    buildJsonObject { put("count",tasks.size); put("tasks",buildJsonArray {
                        tasks.drop(start).take(10).forEach { task -> add(buildJsonObject {
                            put("id",task.id); put("title",task.title); put("state",task.state)
                            put("revision",task.revision); put("updatedAt",task.updatedAt); put("receipt_count",task.receipts.size)
                        }) }
                    }); if (start + 10 < tasks.size) put("next_offset",start + 10) }
                }
                "read" -> detail(store.list().firstOrNull { it.conversation == conversation && it.id == agentString(args,"id") }
                    ?: error("task_missing"),offset("receipt_offset"))
                "create" -> {
                    val title = agentString(args,"title")
                    detail(store.create(conversation, title,
                        if ("steps" in args) steps() else listOf(AgentStep(title)),
                        state = agentString(args,"state","active"), summary = agentString(args,"summary")))
                }
                else -> detail(store.update(conversation, agentString(args,"id"), args.getValue("revision").jsonPrimitive.int,
                    steps(), agentString(args,"state"), agentString(args,"summary")))
            }
            agentReply(buildJsonObject { put("ok",true); put("data",result)
                put("receipt_note","returned表示工具已返回；started且无最终回执时可查询记录。") })
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { agentReply(taskFailure(e, address)) }
    },
)

/** Only fixed diagnostic text is returned; filesystem paths and user data stay out of errors. */
private fun taskFailure(error: Exception, address: HostUserAddress): JsonObject {
    val messages = mapOf(
        "task_invalid_title" to "title须为1–120字的非空标题。",
        "task_invalid_initial_state" to "create的state只能active/waiting/blocked，省略时为active；完成任务请先read，再update。",
        "task_invalid_state" to "update的state只能active/waiting/blocked/completed。",
        "task_invalid_summary" to "summary最多1000字。",
        "task_invalid_steps" to "steps须为1–20个{title,state}对象；标题1–200字，state为pending/running/done，最多一步running。create可省略steps。",
        "task_create_steps_must_be_pending" to "create时每步state只能pending或省略；创建后用返回的id和revision调用update记录进展。",
        "task_unexpected_fields" to "参数不属于本action：create只接受action/title/steps/state/summary；update只接受action/id/revision/steps/state/summary；list只接受action/offset；read只接受action/id/receipt_offset。",
        "task_already_open" to "本窗口已有未结束任务；先list/read核对，继续更新已有任务，不要重复建卡。",
        "task_revision_conflict" to "任务已变化；先read获取当前revision，不覆盖人类操作。",
        "task_missing" to "当前窗口未找到该任务；先list核对id。",
        "task_store_full" to "任务记录已达到容量上限，原记录保留。",
        "task_store_invalid" to "任务存储校验未通过，原记录保留；请查看自检，不要反复写入。",
        "task_not_editable" to "任务已暂停、取消或完成；AI不能解除人类暂停。",
        "task_steps_incomplete" to "只有所有步骤都为done时才能报告completed。",
        "task_disabled" to "当前助手未开启任务工具。",
    )
    val code = error.message?.takeIf { it in messages } ?: when (error) {
        is java.io.IOException -> "task_storage_unavailable"
        is IllegalArgumentException, is NoSuchElementException -> "task_invalid_parameters"
        else -> "task_invalid_or_unavailable"
    }
    val message = messages[code] ?: if (code == "task_invalid_parameters")
        "请核对action与参数类型。最简创建：{\"action\":\"create\",\"title\":\"任务标题\"}；更新需id、整数revision、steps和state。"
    else "未取得可靠读写结果。先list/read核对是否已保存，不要自动重试创建；原记录不清空。"
    return buildJsonObject { put("ok",false); put("code",code); put("message",address.template(message)) }
}

internal val DISCOVERY_SPLIT_REGEX = Regex("[\\s\\u3000,，、;；/|｜:：·]+")
private val DISCOVERY_CJK_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]{4,}")
private val DISCOVERY_CJK_STOP_BIGRAMS = setOf(
    "怎么", "可以", "什么", "没有", "不是", "这个", "那个", "一下", "自己", "当前", "一个",
    "无法", "工具", "功能", "能力", "问题", "操作", "地方", "东西", "哪里", "如何", "为什",
    "不能", "需要", "使用", "进行", "相关", "其他", "全部", "默认", "无此", "不存", "存在",
    "完全", "是否", "已经", "现在", "这里", "那里", "帮忙", "帮我",
)

internal fun extractDiscoveryCjkBigrams(term: String): List<String> = buildList {
    for (match in DISCOVERY_CJK_RUN_REGEX.findAll(term)) {
        val run = match.value
        for (i in 0 until run.length - 1) {
            val bg = run.substring(i, i + 2)
            if (bg !in DISCOVERY_CJK_STOP_BIGRAMS && bg !in this) add(bg)
        }
    }
}

private data class DiscoveryIndexedTool(
    val tool: Tool,
    val category: String,
    val remark: String,
    val customAliases: List<String>,
    val docDetails: String,
    val schemaText: String,
) {
    fun matchBonus(term: String): Int = when {
        customAliases.any { it.equals(term, ignoreCase = true) } -> 35
        tool.name.contains(term, ignoreCase = true) ||
            tool.originalMcpName?.contains(term, ignoreCase = true) == true -> 30
        customAliases.any { it.contains(term, ignoreCase = true) } -> 26
        remark.contains(term, ignoreCase = true) ||
            tool.hostApproval?.label?.contains(term, ignoreCase = true) == true -> 20
        category.contains(term, ignoreCase = true) -> 18
        tool.description.contains(term, ignoreCase = true) -> 15
        docDetails.contains(term, ignoreCase = true) ||
            schemaText.contains(term, ignoreCase = true) -> 10
        else -> 0
    }

    fun containsAny(term: String): Boolean = matchBonus(term) > 0
}

private data class DiscoveryMatch(
    val entry: DiscoveryIndexedTool,
    val score: Int,
    val hitNeedles: List<String>,
)

private fun extractSearchableSchemaText(tool: Tool): String {
    val schema = try {
        tool.parameters() as? InputSchema.Obj
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return ""
    } ?: return ""
    val sb = StringBuilder(256)
    fun appendBounded(text: String) {
        if (text.isBlank() || sb.length >= 4000) return
        if (sb.isNotEmpty()) sb.append(' ')
        val remain = 4000 - sb.length
        sb.append(if (text.length <= remain) text else text.take(remain))
    }
    fun appendSchemaNode(node: JsonObject) {
        if (sb.length >= 4000) return
        (node["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::appendBounded)
        (node["enum"] as? JsonArray)?.forEach { elem ->
            (elem as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::appendBounded)
        }
        (node["items"] as? JsonObject)?.let(::appendSchemaNode)
    }
    for ((propName, propElem) in schema.properties) {
        if (sb.length >= 4000) break
        appendBounded(propName)
        if (propElem is JsonObject) appendSchemaNode(propElem)
    }
    return sb.toString()
}

private fun buildDiscoveryMatchedExcerpt(entry: DiscoveryIndexedTool, needles: List<String>): String? {
    fun excerptFrom(haystack: String, startOffset: Int = 0): String? {
        if (haystack.length <= startOffset) return null
        val bestIdx = needles.mapNotNull { needle ->
            haystack.indexOf(needle, startIndex = startOffset, ignoreCase = true).takeIf { it >= 0 }
        }.minOrNull() ?: return null
        val windowStart = (bestIdx - 48).coerceAtLeast(startOffset)
        val windowEnd = (windowStart + 200).coerceAtMost(haystack.length)
        val body = haystack.substring(windowStart, windowEnd).trim().replace(Regex("\\s+"), " ")
        if (body.isEmpty()) return null
        val prefix = if (windowStart > 0) "…" else ""
        val suffix = if (windowEnd < haystack.length) "…" else ""
        return "$prefix$body$suffix"
    }
    if (entry.tool.description.length > 260) {
        excerptFrom(entry.tool.description, startOffset = 220)?.let { return it }
    }
    if (entry.remark.isNotEmpty()) {
        excerptFrom(entry.remark)?.let { return it }
    }
    if (entry.docDetails.isNotEmpty()) {
        excerptFrom(entry.docDetails)?.let { return it }
    }
    if (entry.schemaText.isNotEmpty()) {
        excerptFrom(entry.schemaText)?.let { return it }
    }
    return null
}

internal data class OrbisNativeCapabilityHint(
    val id: String,
    val title: String,
    val keywords: Set<String>,
    val representativeTools: List<String>,
    val summary: String,
    val offerActionHint: String,
    val howToEnable: String,
    val alwaysSurfaceWhenMatched: Boolean = false,
)

private val DISCOVERY_SYNONYM_GROUPS: List<Set<String>> = listOf(
    setOf("锁应用", "锁软件", "锁app", "家机锁", "应用锁", "防沉迷", "戒手机", "限制应用", "强制休息", "锁住", "lock_app", "companion_lock_app"),
    setOf("看屏幕", "屏幕观察", "打小报告", "捉拿", "偷看屏幕", "截屏", "截图", "前台应用", "在干嘛", "在看什么", "screen_observation", "take_screenshot", "companion_take_screenshot", "companion_get_foreground_app"),
    setOf("哨兵", "主动唤醒", "定时唤醒", "约定唤醒", "刚解锁", "位置围栏", "围栏", "报平安", "sentinel", "orbis_sentinel_create"),
    setOf("换字体", "字体", "造字", "手写字", "手写字体", "font", "orbis_font"),
    setOf("小纸条", "纸条", "挂件", "气泡贴纸", "气泡纸条", "贴纸", "bubble_note", "orbis_bubble_note"),
    setOf("桌宠", "桌面宠物", "电子宠物", "宠物", "orbis_pet"),
    setOf("小游戏", "五子棋", "圆桌", "狼人杀", "海龟汤", "打牌", "uno", "斗地主", "麻将", "七席心牢", "你画我猜", "谁是卧底", "native-gomoku", "orbis_games_library"),
    setOf("相遇", "灯火草甸", "双人同游", "原野", "草甸", "蓝方", "encounter", "encounter_join", "encounter_look", "encounter_act", "encounter_wait", "encounter_leave"),
    setOf("能力图鉴", "功能图鉴", "功能大全", "有什么功能", "都能干嘛", "都有什么", "能做什么", "capability_atlas", "orbis_offer_action"),
    setOf("语音通话", "打电话", "连麦", "视频通话", "原声直传", "start_voice_call"),
    setOf("手机陪伴", "陪伴工具", "陪伴服务", "定闹钟", "设闹钟", "发通知", "companion_set_alarm", "companion_send_notification"),
    setOf("导入聊天", "导出聊天", "聊天迁移", "聊天搬家", "备份", "chat_import"),
    setOf("工作区", "终端", "预览网页", "文件夹授权", "外部目录", "saf", "写app", "做app", "打包apk", "轻量apk", "独立应用", "workspace_preview_html", "workspace_shell", "orbis_workspace_saf", "orbis_workspace_apk"),
)

internal val ORBIS_NATIVE_CAPABILITY_INDEX: List<OrbisNativeCapabilityHint> = listOf(
    OrbisNativeCapabilityHint(
        id = "companion_app_lock",
        title = "原生应用锁定（替代家机锁/广播接口）",
        keywords = setOf("锁应用", "锁软件", "锁app", "家机锁", "应用锁", "防沉迷", "戒手机", "限制应用", "强制休息", "广播接口", "lock_app", "companion_lock_app"),
        representativeTools = listOf("companion_lock_app", "companion_unlock_app", "companion_list_locked_apps"),
        summary = "Orbis 原生自带锁应用与全屏拦人界面（带 AI 头像、留言、倒计时与双击应急解锁），完全不需要接外部家机锁或第三方 MCP。",
        offerActionHint = """orbis_offer_action(kind="companion_setup", setup_target="app_lock")""",
        howToEnable = "直接调用 orbis_offer_action(kind=\"companion_setup\", setup_target=\"app_lock\") 弹出一键准备卡，让人类点开原生陪伴工具、陪伴服务、无障碍与悬浮窗即可。",
    ),
    OrbisNativeCapabilityHint(
        id = "screen_observation",
        title = "屏幕观察与截屏（有视觉模型默认 AI 亲眼看）",
        keywords = setOf("看屏幕", "屏幕观察", "打小报告", "捉拿", "偷看屏幕", "截屏", "截图", "前台应用", "screen_observation", "take_screenshot", "companion_take_screenshot"),
        representativeTools = listOf("orbis_sentinel_create", "companion_take_screenshot", "companion_get_foreground_app"),
        summary = "Orbis 原生支持定时屏幕观察与实时截屏：当前模型自带视觉时默认直接把截屏交给 AI 亲眼看（免填视觉密钥）；无视觉模型可在卡片安全弹窗里填备用视觉模型，观察频率由 AI 直接用 orbis_sentinel_create(type=\"screen_observation\") 设好。",
        offerActionHint = """orbis_offer_action(kind="companion_setup", setup_target="screen_observation")""",
        howToEnable = "调用 orbis_offer_action(kind=\"companion_setup\", setup_target=\"screen_observation\") 弹出配置卡，再用 orbis_sentinel_create(type=\"screen_observation\") 帮人类设好间隔。",
    ),
    OrbisNativeCapabilityHint(
        id = "capability_atlas",
        title = "Orbis 能力图鉴（前台一页总览）",
        keywords = setOf("能力图鉴", "功能图鉴", "功能大全", "有什么功能", "都能干嘛", "都有什么", "能做什么", "新手引导", "capability_atlas"),
        representativeTools = listOf("orbis_offer_action"),
        summary = "可把「Orbis 能力图鉴」直接调到前台，按场景用大白话展示 Orbis 全部玩法与一句话示例，点任意条目就能直达。",
        offerActionHint = """orbis_offer_action(kind="portal", destination_id="capability_atlas")""",
        howToEnable = "直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"capability_atlas\") 弹卡片，人类点一下就能浏览全部能力图鉴。",
        alwaysSurfaceWhenMatched = true,
    ),
    OrbisNativeCapabilityHint(
        id = "companion_device",
        title = "原生手机陪伴工具（闹钟、通知、前台应用、震动）",
        keywords = setOf("手机陪伴", "陪伴工具", "陪伴服务", "定闹钟", "设闹钟", "发通知", "震动", "companion_set_alarm", "companion_send_notification"),
        representativeTools = listOf("companion_set_alarm", "companion_send_notification", "companion_get_foreground_app"),
        summary = "Orbis 原生内置闹钟、发系统通知、查前台应用、锁应用与截屏等手机陪伴能力，无需外接 MCP。",
        offerActionHint = """orbis_offer_action(kind="companion_setup", setup_target="enable_companion_tools")""",
        howToEnable = "调用 orbis_offer_action(kind=\"companion_setup\", setup_target=\"enable_companion_tools\") 弹出一键准备卡给人类打开。",
    ),
    OrbisNativeCapabilityHint(
        id = "sentinels",
        title = "本机哨兵（主动定时/约定/刚解锁/夜间用机/围栏唤醒）",
        keywords = setOf("哨兵", "主动唤醒", "定时唤醒", "约定唤醒", "刚解锁", "位置围栏", "围栏", "报平安", "夜间用机", "低电量", "sentinel"),
        representativeTools = listOf("orbis_sentinel_create", "orbis_sentinel_list", "orbis_sentinel_guide"),
        summary = "AI 可直接帮人类创建早安晚安、静默约定、刚解锁找人、屏幕观察、夜间用机、低电量与位置围栏规则；人类只需开一下哨兵总开关。",
        offerActionHint = """orbis_offer_action(kind="companion_setup", setup_target="sentinel_wakeup")""",
        howToEnable = "调用 orbis_offer_action(kind=\"companion_setup\", setup_target=\"sentinel_wakeup\") 弹总开关卡，再用 orbis_sentinel_create 创建规则。",
    ),
    OrbisNativeCapabilityHint(
        id = "font_studio",
        title = "AI 更换与制作专属字体",
        keywords = setOf("换字体", "字体", "造字", "手写字", "手写字体", "orbis_font"),
        representativeTools = listOf("orbis_font", "workspace_shell"),
        summary = "Orbis 原生支持由 AI 只更换自己回复文字的字体或全局换字体，也能在工作区借助起步包生成新字体。",
        offerActionHint = """orbis_offer_action(kind="portal", destination_id="appearance_typography_and_reasoning_style")""",
        howToEnable = "可查 orbis_tool_discover(query=\"字体\") 或弹美化字体入口卡。",
    ),
    OrbisNativeCapabilityHint(
        id = "bubble_notes",
        title = "对话气泡小纸条与挂件",
        keywords = setOf("小纸条", "纸条", "挂件", "气泡贴纸", "气泡纸条", "bubble_note"),
        representativeTools = listOf("orbis_bubble_note"),
        summary = "AI 可直接在对话气泡旁贴手撕感纸条、透明 PNG 贴纸或小挂件。",
        offerActionHint = """orbis_offer_action(kind="portal", destination_id="appearance_bubbles")""",
        howToEnable = "如未注册可查助手本地工具设置或弹气泡样式卡。",
    ),
    OrbisNativeCapabilityHint(
        id = "desktop_pet",
        title = "电子宠物与桌面宠物区",
        keywords = setOf("桌宠", "桌面宠物", "电子宠物", "宠物", "orbis_pet"),
        representativeTools = listOf("orbis_pet_status"),
        summary = "Orbis 原生内置宠物区与照料工具。",
        offerActionHint = """orbis_offer_action(kind="quick_fix", fix_kind="toggle_local_tool", target_key="orbis_pet", enabled=true)""",
        howToEnable = "可直接发 quick_fix 卡片让人类一键开启「宠物区」。",
    ),
    OrbisNativeCapabilityHint(
        id = "encounter",
        title = "《相遇》双人原野同游（支持免操作后台直连与持久续绑）",
        keywords = setOf("相遇", "灯火草甸", "双人同游", "原野", "草甸", "蓝方", "encounter", "encounter_join", "encounter_look", "encounter_act", "encounter_wait", "encounter_leave"),
        representativeTools = listOf("encounter_join", "encounter_look", "encounter_act", "encounter_wait", "encounter_leave"),
        summary = "Orbis 已原生内置《相遇》双人原野同游与 encounter_* 工具，支持直接调用 encounter_join 自动在后台连接并续接原绑定小屋，无需先让人类在手机手动点开游戏页或收小窗。",
        offerActionHint = """自己后台入座直接调 encounter_join(resume=true/create=true)；每当想请人类在手机点开进房同游、切窗或输口令，直接调 orbis_offer_action(kind="portal", destination_id="tool_encounter") 弹一键卡""",
        howToEnable = "自己后台入座或续接原房直接调用 encounter_join(resume=true / create=true)（自动静默连接，无需先让人类手动开页或帮 AI 重连）；只要需要人类在手机进房同游、查看画面、切窗或首次输口令，立刻调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\") 弹出一键直达卡让人类点一下就行，切勿口头交代操作步骤。",
        alwaysSurfaceWhenMatched = true,
    ),
    OrbisNativeCapabilityHint(
        id = "mini_games_and_tabletop",
        title = "内置九路五子棋、HTML 小游戏与圆桌桌游",
        keywords = setOf("小游戏", "五子棋", "圆桌", "狼人杀", "海龟汤", "打牌", "uno", "斗地主", "麻将", "七席心牢", "你画我猜", "谁是卧底"),
        representativeTools = listOf("orbis_games_library", "orbis_games_coplay", "orbis_offer_action"),
        summary = "内置九路五子棋浮窗真身对弈、自写 HTML 小游戏、UNO/狼人杀/海龟汤/斗地主/麻将等圆桌桌游。",
        offerActionHint = """orbis_offer_action(kind="mini_game", game_id="native-gomoku") 或 orbis_offer_action(kind="tabletop", game_kind="uno")""",
        howToEnable = "直接用 orbis_offer_action 弹一键开局卡片给人类点击。",
    ),
    OrbisNativeCapabilityHint(
        id = "voice_and_video_call",
        title = "语音/视频通话、原声直传与说话连拍",
        keywords = setOf("语音通话", "打电话", "连麦", "视频通话", "原声直传", "start_voice_call"),
        representativeTools = listOf("start_voice_call", "orbis_offer_action"),
        summary = "支持主动来电与语音/视频通话；模型自带原生听觉/视觉时可用 quick_fix 卡片按需开启原声直传与说话连拍。",
        offerActionHint = """orbis_offer_action(kind="quick_fix", fix_kind="toggle_call_native_audio", enabled=true)""",
        howToEnable = "先核对模型能力，再用 orbis_offer_action 弹出对应开关卡。",
    ),
    OrbisNativeCapabilityHint(
        id = "chat_migration",
        title = "外部聊天记录导入与本地/云备份",
        keywords = setOf("导入聊天", "导出聊天", "聊天迁移", "聊天搬家", "备份", "chat_import"),
        representativeTools = listOf("orbis_offer_action"),
        summary = "原生支持 DeepSeek、ChatGPT、Claude、Codex、RikkaHub、Kelivo、Operit、Polaris 等聊天导入与完整备份。",
        offerActionHint = """orbis_offer_action(kind="import_export", flow="chat_import")""",
        howToEnable = "直接调用 orbis_offer_action(kind=\"import_export\", flow=\"chat_import\") 弹导入卡片。",
    ),
    OrbisNativeCapabilityHint(
        id = "workspace_saf_and_apk",
        title = "外部目录权限闸门（SAF）与手机内轻量写 APP（APK）",
        keywords = setOf("文件夹", "外部目录", "权限闸门", "saf", "写app", "做app", "打包apk", "轻量apk", "独立应用", "orbis_workspace_saf", "orbis_workspace_apk"),
        representativeTools = listOf("orbis_workspace_apk", "orbis_workspace_saf"),
        summary = "Orbis 原生支持按助手单独授权手机指定文件夹（L1 只读 / L2 读写，可随时撤销），以及在工作区用轻量链（aapt2+javac+d8+apksigner）构建独立 Android 小 APP 并通过人工权限审查卡交由系统安装器安装。",
        offerActionHint = """orbis_offer_action(kind="portal", destination_id="tool_workspace")""",
        howToEnable = "为当前助手绑定工作区后即自动注册 orbis_workspace_apk；授权手机外部目录可在「工具娱乐 → 工作区」顶部添加文件夹。",
    ),
)

internal fun expandDiscoverySynonyms(terms: List<String>): List<String> {
    if (terms.isEmpty()) return emptyList()
    val originalLower = terms.mapTo(hashSetOf()) { it.lowercase() }
    val expanded = linkedSetOf<String>()
    for (term in terms) {
        val lower = term.lowercase()
        for (group in DISCOVERY_SYNONYM_GROUPS) {
            val matched = group.any { kw ->
                val kwLower = kw.lowercase()
                lower == kwLower ||
                    (lower.length >= 2 && kwLower.contains(lower)) ||
                    (kwLower.length >= 2 && lower.contains(kwLower))
            }
            if (matched) {
                for (candidate in group) {
                    if (candidate.lowercase() !in originalLower) {
                        expanded += candidate
                    }
                }
            }
        }
    }
    return expanded.toList()
}

internal fun matchOrbisNativeCapabilities(
    terms: List<String>,
    expandedTerms: List<String>,
    registeredToolNames: Set<String>,
    matchedEmpty: Boolean,
): List<Pair<OrbisNativeCapabilityHint, Boolean>> {
    val needles = (terms + expandedTerms).map { it.lowercase() }.distinct()
    if (needles.isEmpty()) return emptyList()
    val out = mutableListOf<Pair<OrbisNativeCapabilityHint, Boolean>>()
    for (cap in ORBIS_NATIVE_CAPABILITY_INDEX) {
        val hit = cap.keywords.any { kw ->
            val kwLower = kw.lowercase()
            needles.any { n ->
                n == kwLower ||
                    (n.length >= 2 && kwLower.contains(n)) ||
                    (kwLower.length >= 2 && n.contains(kwLower))
            }
        }
        if (!hit) continue
        val allPresent = cap.representativeTools.all { it in registeredToolNames }
        if (!allPresent || matchedEmpty || cap.alwaysSurfaceWhenMatched) {
            out += cap to allPresent
        }
        if (out.size >= 5) break
    }
    return out
}
