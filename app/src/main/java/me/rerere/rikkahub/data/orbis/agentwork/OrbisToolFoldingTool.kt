package me.rerere.rikkahub.data.orbis.agentwork

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig

private class FoldingCatalog(val tools: List<Tool>) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FoldingCatalog>
}

/** Include late context tools and restored definitions, scoped to this generation. */
internal fun bindToolFoldingCatalog(tools: List<Tool>): List<Tool> = tools.map { tool ->
    if (tool.name != TOOL_FOLDING_TOOL) tool else tool.copy(execute = { args ->
        withContext(FoldingCatalog(tools)) { tool.execute(args) }
    })
}

internal data class OrbisToolFoldingSnapshot(
    val enabled: Boolean,
    val config: OrbisToolFoldingConfig,
)

/**
 * Pure state-transition helper shared by the AI tool `orbis_tool_folding` and unit tests.
 * Never grants new tool permissions or alters other assistants — only controls whether already-enabled
 * tools are sent directly, folded into `orbis_tool_call`, or wire-compacted.
 */
internal fun applyToolFoldingUpdate(
    current: OrbisToolFoldingSnapshot,
    allToolNames: List<String>,
    enabled: Boolean? = null,
    compactDirect: Boolean? = null,
    preset: String? = null,
    fold: List<String> = emptyList(),
    unfold: List<String> = emptyList(),
    lockedDirectNames: Set<String> = emptySet(),
    aliasGroups: Map<String, Set<String>> = emptyMap(),
): Pair<OrbisToolFoldingSnapshot, List<String>> {
    fun equivalents(name: String): Set<String> = buildSet {
        add(name)
        val computed = mcpModelName(name)
        if (computed != name) add(computed)
        aliasGroups[name]?.let(::addAll)
    }
    fun locked(name: String): Boolean = equivalents(name).any { candidate ->
        candidate in lockedDirectNames || isSystemRequiredDirectToolName(candidate)
    }
    var nextEnabled = enabled ?: current.enabled
    var nextConfig = when (preset) {
        "default" -> {
            if (enabled == null) nextEnabled = true
            current.config.copy(
                useDefaultPreset = true,
                foldedTools = emptySet(),
                pinnedDirectTools = emptySet(),
            )
        }
        "all_direct" -> {
            current.config.copy(
                useDefaultPreset = false,
                foldedTools = emptySet(),
                pinnedDirectTools = emptySet(),
            )
        }
        "fold_all" -> {
            if (enabled == null) nextEnabled = true
            val foldable = allToolNames
                .map { it.trim() }
                .filter { it.isNotEmpty() && !locked(it) }
                .toSet()
            current.config.copy(
                useDefaultPreset = false,
                foldedTools = foldable,
                pinnedDirectTools = emptySet(),
            )
        }
        null -> current.config
        else -> error("invalid_preset")
    }

    if (compactDirect != null) {
        nextConfig = nextConfig.copy(compactDirectDescriptions = compactDirect)
    }

    val skippedLocked = mutableListOf<String>()
    var foldedAny = false
    for (raw in fold) {
        val name = raw.trim()
        if (name.isEmpty()) continue
        if (locked(name)) {
            skippedLocked += name
            continue
        }
        nextConfig = toggleToolFoldingInConfig(nextConfig, name, fold = true, extraAliases = equivalents(name))
        foldedAny = true
    }
    if (foldedAny && enabled == null) {
        nextEnabled = true
    }
    for (raw in unfold) {
        val name = raw.trim()
        if (name.isEmpty()) continue
        nextConfig = toggleToolFoldingInConfig(
            config = nextConfig,
            toolName = name,
            fold = false,
            extraAliases = equivalents(name),
            isLockedDirect = locked(name),
        )
    }

    return OrbisToolFoldingSnapshot(enabled = nextEnabled, config = nextConfig) to skippedLocked.distinct()
}

/**
 * AI self-management tool giving the assistant exact parity with the human tool-folding UI:
 * inspect current tools & states, choose custom folded vs direct tools, switch built-in presets,
 * and toggle "全部精简" (compact direct descriptions). Changes take effect on the next turn so
 * the current turn's wire prefix cache remains stable.
 */
internal fun createOrbisToolFoldingTool(
    readState: () -> OrbisToolFoldingSnapshot?,
    saveState: suspend (enabled: Boolean, config: OrbisToolFoldingConfig) -> Boolean,
    catalogProvider: () -> List<Tool>,
    discoveryStore: OrbisToolDiscoveryStore? = null,
): Tool = Tool(
    name = TOOL_FOLDING_TOOL,
    description = "自定义本助手的工具折叠与精简模式（与人类后台勾选权限完全一致，下一轮对话生效）。action=status 查看当前折叠开关、全部精简开关及各工具状态；action=set 可开关折叠(enabled)、开关全部精简(compact_direct：未折叠工具仅发名称与一句话定义)、应用一键预设(preset=default/all_direct/fold_all)，或自定义把常用工具放直出(unfold)、把低频工具折叠(fold)。不会修改工具权限或其他助手。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("status", "set").map(::JsonPrimitive)))
                    put("description", "status 查看当前工具折叠与精简状态；set 保存新的折叠/精简设置。")
                })
                put("enabled", agentProperty("boolean", "仅 set：是否开启工具折叠。"))
                put("compact_direct", agentProperty("boolean", "仅 set：是否开启「全部精简」（未折叠直出工具只发工具名、一句话定义与精简参数结构，已折叠工具保持折叠）。"))
                put("preset", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("default", "all_direct", "fold_all").map(::JsonPrimitive)))
                    put("description", "仅 set：可选一键预设。default=一键默认折叠；all_direct=全部展开直出（再按需勾选折叠）；fold_all=除系统必需外全折叠。")
                })
                put("fold", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("maxItems", 200)
                    put("description", "仅 set：要折叠进 orbis_tool_call 的工具名列表。")
                })
                put("unfold", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("maxItems", 200)
                    put("description", "仅 set：要保留常用直出（不折叠）的工具名列表。")
                })
                put("query", agentProperty("string", "仅 status：按工具名、中文分类、自定义别名或本地备注筛选，最多80字。"))
                put("category", agentProperty("string", "仅 status：按中文分类筛选（如外观与互动、日程与生活、MCP等，最多40字）。"))
                put("filter", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("all", "folded", "direct").map(::JsonPrimitive)))
                    put("description", "仅 status：筛选全部/已折叠/直出工具，默认 all。")
                })
                put("offset", agentProperty("integer", "仅 status：分页偏移，默认0，每页最多60条。"))
            },
            required = listOf("action"),
        )
    },
    needsApproval = { false },
    execute = { rawInput ->
        try {
            val args = rawInput as? JsonObject ?: error("invalid_parameters")
            val action = agentString(args, "action")
            val allowedKeys = when (action) {
                "status" -> setOf("action", "query", "category", "filter", "offset")
                "set" -> setOf("action", "enabled", "compact_direct", "preset", "fold", "unfold")
                else -> error("invalid_action")
            }
            require(args.keys.all { it in allowedKeys }) { "invalid_parameters" }
            val current = readState() ?: error("assistant_unavailable")
            val catalog = currentCoroutineContext()[FoldingCatalog]?.tools ?: catalogProvider()
            val liveCatalog = catalog.filter { it.isSelected() }.distinctBy { it.name }.sortedBy { it.name }

            when (action) {
                "status" -> {
                    val query = agentString(args, "query").trim()
                    require(query.length <= 80) { "invalid_parameters" }
                    val categoryFilter = agentString(args, "category").trim()
                    require(categoryFilter.length <= 40) { "invalid_parameters" }
                    val filter = agentString(args, "filter", "all")
                    require(filter in setOf("all", "folded", "direct")) { "invalid_parameters" }
                    val offset = if ("offset" !in args) 0 else args["offset"]?.jsonPrimitive
                        ?.takeUnless { it.isString }?.intOrNull?.also { require(it in 0..10000) }
                        ?: error("invalid_parameters")

                    data class Item(
                        val name: String,
                        val originalName: String?,
                        val approvalLabel: String?,
                        val category: String,
                        val remark: String?,
                        val aliases: List<String>,
                        val folded: Boolean,
                        val locked: Boolean,
                    )
                    val allItems = liveCatalog.map { tool ->
                        val locked = isSystemRequiredDirectTool(tool)
                        val folded = current.enabled && !locked && isToolFolded(tool, current.config)
                        Item(
                            name = tool.name,
                            originalName = tool.originalMcpName,
                            approvalLabel = tool.hostApproval?.label,
                            category = orbisToolCategory(tool),
                            remark = orbisLocalToolRemark(tool.name),
                            aliases = discoveryStore?.aliasesFor(tool).orEmpty(),
                            folded = folded,
                            locked = locked,
                        )
                    }
                    val filtered = allItems.filter { item ->
                        val matchFilter = when (filter) {
                            "folded" -> item.folded
                            "direct" -> !item.folded
                            else -> true
                        }
                        val matchCategory = categoryFilter.isEmpty() ||
                            item.category.contains(categoryFilter, ignoreCase = true)
                        val matchQuery = query.isEmpty() ||
                            item.name.contains(query, ignoreCase = true) ||
                            (item.originalName?.contains(query, ignoreCase = true) == true) ||
                            (item.approvalLabel?.contains(query, ignoreCase = true) == true) ||
                            item.category.contains(query, ignoreCase = true) ||
                            (item.remark?.contains(query, ignoreCase = true) == true) ||
                            item.aliases.any { it.contains(query, ignoreCase = true) }
                        matchFilter && matchCategory && matchQuery
                    }
                    val page = filtered.drop(offset).take(60)
                    agentReply(buildJsonObject {
                        put("ok", true)
                        put("enabled", current.enabled)
                        put("compact_direct", current.config.compactDirectDescriptions)
                        put("use_default_preset", current.config.useDefaultPreset)
                        put("folded_overrides", JsonArray(current.config.foldedTools.sorted().map(::JsonPrimitive)))
                        put("pinned_direct_overrides", JsonArray(current.config.pinnedDirectTools.sorted().map(::JsonPrimitive)))
                        put("total_tools", allItems.size)
                        put("direct_count", allItems.count { !it.folded })
                        put("folded_count", allItems.count { it.folded })
                        put("matched", filtered.size)
                        put("offset", offset)
                        if (query.isEmpty() && categoryFilter.isEmpty()) {
                            val grouped = allItems.groupBy { it.category }.toSortedMap()
                            put("categories", buildJsonArray {
                                for ((cat, items) in grouped) {
                                    add(buildJsonObject {
                                        put("category", cat)
                                        put("total", items.size)
                                        put("folded", items.count { it.folded })
                                    })
                                }
                            })
                        }
                        put("tools", buildJsonArray {
                            for (item in page) {
                                add(buildJsonObject {
                                    put("name", item.name)
                                    put("category", item.category)
                                    item.originalName?.let { put("original_name", it) }
                                    // Local Orbis tools only: never invent remarks for MCP/external tools.
                                    item.remark?.let { put("remark", it) }
                                    if (item.aliases.isNotEmpty()) {
                                        put("aliases", JsonArray(item.aliases.map(::JsonPrimitive)))
                                    }
                                    put("folded", item.folded)
                                    if (item.locked) put("locked_direct", true)
                                })
                            }
                        })
                        if (offset + page.size < filtered.size) put("next_offset", offset + page.size)
                    })
                }
                else -> {
                    fun optionalBool(key: String): Boolean? = if (key !in args) null else {
                        val p = args[key] as? JsonPrimitive ?: error("invalid_parameters")
                        if (p.isString) error("invalid_parameters")
                        p.booleanOrNull ?: error("invalid_parameters")
                    }
                    fun optionalStringList(key: String): List<String> = if (key !in args) emptyList() else {
                        val arr = args[key] as? JsonArray ?: error("invalid_parameters")
                        require(arr.size <= 200) { "invalid_parameters" }
                        arr.map { elem ->
                            val p = elem as? JsonPrimitive ?: error("invalid_parameters")
                            require(p.isString) { "invalid_parameters" }
                            val text = p.content.trim()
                            require(text.length in 1..200) { "invalid_parameters" }
                            text
                        }
                    }
                    val enabledArg = optionalBool("enabled")
                    val compactArg = optionalBool("compact_direct")
                    val presetArg = if ("preset" !in args) null else agentString(args, "preset").also {
                        require(it in setOf("default", "all_direct", "fold_all")) { "invalid_preset" }
                    }
                    val foldList = optionalStringList("fold")
                    val unfoldList = optionalStringList("unfold")

                    val boundNames = buildSet {
                        liveCatalog.filter { it.requiresStDirectCall() }.forEach { tool ->
                            add(tool.name)
                            tool.originalMcpName?.let { add(it) }
                        }
                    }
                    val aliasGroups = buildMap<String, Set<String>> {
                        for (tool in liveCatalog) {
                            val orig = tool.originalMcpName ?: continue
                            val pair = setOf(tool.name, orig)
                            put(tool.name, pair)
                            put(orig, pair)
                        }
                    }
                    val (updated, skippedLocked) = applyToolFoldingUpdate(
                        current = current,
                        allToolNames = liveCatalog.map { it.name },
                        enabled = enabledArg,
                        compactDirect = compactArg,
                        preset = presetArg,
                        fold = foldList,
                        unfold = unfoldList,
                        lockedDirectNames = boundNames,
                        aliasGroups = aliasGroups,
                    )
                    val limitViolation = toolFoldingOverrideLimitViolation(updated.config)
                    if (limitViolation != null) {
                        val (field, requestedCount) = limitViolation
                        agentReply(buildJsonObject {
                            put("ok", false)
                            put("saved", false)
                            put("code", "override_limit_exceeded")
                            put("limit", ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT)
                            put("field", field)
                            put("requested_count", requestedCount)
                            put(
                                "message",
                                "单组覆盖列表最多保存 $ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT 项（本次需保存 $requestedCount 项），已拒绝保存且未截断原设置；建议改用 preset=default 后仅微调少量例外项。",
                            )
                        })
                    } else {
                        val saved = saveState(updated.enabled, updated.config)
                        if (!saved) {
                            error(if (readState() == null) "assistant_unavailable" else "save_failed")
                        }
                        val effective = readState() ?: error("assistant_unavailable")
                        val nextFoldedCount = if (!effective.enabled) 0 else liveCatalog.count {
                            isToolFolded(it, effective.config)
                        }
                        val nextDirectCount = (liveCatalog.size - nextFoldedCount).coerceAtLeast(0)
                        agentReply(buildJsonObject {
                            put("ok", true)
                            put("saved", true)
                            put("effective_on", "next_turn")
                            put("enabled", effective.enabled)
                            put("compact_direct", effective.config.compactDirectDescriptions)
                            put("use_default_preset", effective.config.useDefaultPreset)
                            put("direct_count", nextDirectCount)
                            put("folded_count", nextFoldedCount)
                            if (skippedLocked.isNotEmpty()) {
                                put("skipped_locked_direct", JsonArray(skippedLocked.map(::JsonPrimitive)))
                            }
                            put("note", "已保存本助手的工具折叠与精简设置，将在下一条新消息生效（不破坏本轮前缀缓存）。")
                        })
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = e.message?.takeIf {
                it in setOf("invalid_parameters", "invalid_action", "invalid_preset", "assistant_unavailable", "save_failed")
            } ?: "tool_folding_failed"
            agentReply(buildJsonObject {
                put("ok", false)
                put("code", code)
                put("message", when (code) {
                    "invalid_preset" -> "preset 只能是 default、all_direct 或 fold_all。"
                    "invalid_action" -> "action 只能是 status 或 set。"
                    "assistant_unavailable" -> "当前助手配置暂不可用，未修改。"
                    "save_failed" -> "保存失败，原设置保持不变。"
                    else -> "参数格式有误；可先调用 orbis_tool_folding(action=status) 查看当前工具列表。"
                })
            })
        }
    },
)
