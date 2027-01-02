package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.matchesMcpModelName
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig

/**
 * Zero-capability-loss tool schema optimizer ("Deferred Tool Proxy").
 *
 * Keeps a static, deterministic core toolset directly in `tools[]` (preserving upstream prefix cache
 * and StillerBrain gateway tool-lineage checks with `wire_tools_changed == false`), while folding
 * hundreds of lower-frequency MCP/cloud/companion/built-in schemas behind `orbis_tool_discover` +
 * `orbis_tool_call`. Every folded tool remains 100% callable with full host approval, revision,
 * boundary, and replay-safety checks enforced by `GenerationLoop`.
 */
internal const val DEFERRED_CALL_TOOL = "orbis_tool_call"
internal const val TOOL_FOLDING_TOOL = "orbis_tool_folding"
internal const val ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT = 500

internal fun sanitizeToolFoldingConfig(config: OrbisToolFoldingConfig): OrbisToolFoldingConfig = config.copy(
    foldedTools = config.foldedTools.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        .take(ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT).toSet(),
    pinnedDirectTools = config.pinnedDirectTools.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        .take(ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT).toSet(),
)

internal fun toolFoldingOverrideLimitViolation(config: OrbisToolFoldingConfig): Pair<String, Int>? {
    val foldedSize = config.foldedTools.map { it.trim() }.filter { it.isNotEmpty() }.distinct().size
    if (foldedSize > ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT) return "folded_tools" to foldedSize
    val pinnedSize = config.pinnedDirectTools.map { it.trim() }.filter { it.isNotEmpty() }.distinct().size
    if (pinnedSize > ORBIS_TOOL_FOLDING_OVERRIDE_LIMIT) return "pinned_direct_tools" to pinnedSize
    return null
}

private val SYSTEM_REQUIRED_DIRECT_TOOL_NAMES = setOf(
    DISCOVERY_TOOL,
    DEFERRED_CALL_TOOL,
    TOOL_FOLDING_TOOL,
    me.rerere.rikkahub.data.ai.compaction.COMPACT_TOOL_NAME,
    "orbis_pat",
)

private val CORE_DIRECT_TOOL_NAMES = setOf(
    // Discovery, proxy, folding, tasks, action cards, self-check & help
    DISCOVERY_TOOL,
    DEFERRED_CALL_TOOL,
    TOOL_FOLDING_TOOL,
    TASK_TOOL,
    me.rerere.rikkahub.ui.components.message.ORBIS_OFFER_ACTION_TOOL_NAME,
    "orbis_help",
    "orbis_self_check",
    "ask_user",
    "orbis_device",
    "orbis_list_windows",
    "orbis_return_to_chat",
    // Context, compaction, memory, images & chat history
    "compact",
    "context_compaction_status",
    "context_compaction_history",
    "orbis_context_prune",
    "orbis_segment_archive",
    "orbis_history_reasoning",
    "orbis_reasoning_optimize",
    "orbis_memory",
    "orbis_list_current_images",
    "orbis_st_self_model_authorize",
    "orbis_recall_message",
    "orbis_current_history",
    "recent_chats",
    "conversation_search",
    "conversation_read",
    // Daily companion interaction, search, time & core sentinels
    "orbis_pat",
    "orbis_body",
    "orbis_desire",
    "orbis_photo_wall",
    "orbis_avatar",
    "orbis_stickers",
    "orbis_sticker_compress",
    "orbis_voice_note",
    "orbis_music",
    "search_web",
    "scrape_web",
    "get_time_info",
    "orbis_sentinel_list",
    "orbis_sentinel_read",
    "orbis_sentinel_create",
    "orbis_sentinel_update",
    "orbis_sentinel_rebind",
    "orbis_sentinel_delete",
    // Active-session, privacy & boundary safety tools
    "orbis_boundary",
    "orbis_boundary_recovery",
    "start_voice_call",
    "end_voice_call",
    "start_video_call",
    "orbis_screen_peek_now",
    "orbis_video_frame_now",
    "orbis_video_inspect",
    "orbis_pdf_read",
    "orbis_atlas_snapshot",
    "orbis_model_timeline",
    // Active Encounter co-play tools (only registered while an Encounter window is bound to this chat)
    "encounter_join",
    "encounter_look",
    "encounter_act",
    "encounter_wait",
    "encounter_leave",
)

internal fun isSystemRequiredDirectToolName(toolName: String): Boolean =
    toolName in SYSTEM_REQUIRED_DIRECT_TOOL_NAMES ||
        me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName(toolName)

// ST binds the outer call to the advertised tool schema before it reaches Orbis.
internal fun hasStExecutionBinding(schema: InputSchema?, remoteName: String): Boolean {
    val marker = (schema as? InputSchema.Obj)?.properties?.get("execution_ref") as? JsonObject ?: return false
    return remoteName.isNotBlank() &&
        marker["x-stbrain-execution-contract"] == JsonPrimitive("st-execution/1") &&
        marker["x-stbrain-execution-tool"] == JsonPrimitive(remoteName)
}

internal fun Tool.requiresStDirectCall(): Boolean {
    val id = hostApproval?.stableId ?: return false
    // bindToolApproval scopes MCP identities to the owning assistant.
    val mcpId = when {
        id.startsWith("mcp:") -> id
        kotlin.uuid.Uuid.parseOrNull(id.substringBefore(':')) != null -> id.substringAfter(':')
        else -> return false
    }
    if (!mcpId.startsWith("mcp:")) return false
    val remoteName = mcpId.removePrefix("mcp:").substringAfter(':', "")
    return hasStExecutionBinding(parameters(), remoteName)
}

internal fun isSystemRequiredDirectTool(tool: Tool, pendingToolNames: Set<String> = emptySet()): Boolean {
    if (isSystemRequiredDirectToolName(tool.name) || tool.requiresStDirectCall()) return true
    if (pendingToolNames.any { tool.matchesMcpModelName(it) || tool.name == it }) return true
    return false
}

internal fun isDefaultCoreDirectToolName(
    toolName: String,
    approvalLabel: String? = null,
    originalMcpName: String? = null,
): Boolean {
    if (toolName in CORE_DIRECT_TOOL_NAMES) return true
    if (originalMcpName != null && originalMcpName in CORE_DIRECT_TOOL_NAMES) return true
    if (me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName(toolName)) return true
    if (toolName.startsWith("mcp__StillerBrain__", ignoreCase = true)) return true
    val canonical = originalMcpName ?: toolName
    if (canonical.startsWith("mcp__StillerBrain", ignoreCase = true)) {
        val serverSegment = canonical.removePrefix("mcp__").substringBefore("__", missingDelimiterValue = "")
        if (serverSegment.startsWith("StillerBrain", ignoreCase = true)) return true
    }
    if (approvalLabel?.startsWith("MCP StillerBrain", ignoreCase = true) == true) return true
    return false
}

internal fun isCoreDirectTool(tool: Tool, pendingToolNames: Set<String> = emptySet()): Boolean {
    if (isDefaultCoreDirectToolName(tool.name, tool.hostApproval?.label, tool.originalMcpName) || tool.requiresStDirectCall()) return true
    if (pendingToolNames.any { tool.matchesMcpModelName(it) || tool.name == it }) return true
    return false
}

internal fun isToolNameFolded(
    toolName: String,
    config: OrbisToolFoldingConfig,
    originalMcpName: String? = null,
    approvalLabel: String? = null,
    extraAliases: Set<String> = emptySet(),
): Boolean {
    if (isSystemRequiredDirectToolName(toolName) ||
        (originalMcpName != null && isSystemRequiredDirectToolName(originalMcpName))
    ) return false
    val computedAlias = mcpModelName(toolName).takeIf { it != toolName }
    val originalAlias = originalMcpName?.let { orig -> mcpModelName(orig).takeIf { it != orig } }
    fun matches(set: Set<String>): Boolean {
        if (set.isEmpty()) return false
        if (toolName in set) return true
        if (computedAlias != null && computedAlias in set) return true
        if (originalMcpName != null && originalMcpName in set) return true
        if (originalAlias != null && originalAlias in set) return true
        return extraAliases.any { it in set }
    }
    if (matches(config.pinnedDirectTools)) return false
    if (matches(config.foldedTools)) return true
    return if (config.useDefaultPreset) !isDefaultCoreDirectToolName(toolName, approvalLabel, originalMcpName) else false
}

internal fun isToolFolded(
    tool: Tool,
    config: OrbisToolFoldingConfig,
    pendingToolNames: Set<String> = emptySet(),
): Boolean {
    if (isSystemRequiredDirectTool(tool, pendingToolNames)) return false
    return isToolNameFolded(tool.name, config, tool.originalMcpName, tool.hostApproval?.label)
}

internal fun toggleToolFoldingInConfig(
    config: OrbisToolFoldingConfig,
    toolName: String,
    fold: Boolean,
    extraAliases: Set<String> = emptySet(),
    isLockedDirect: Boolean = false,
): OrbisToolFoldingConfig {
    val equivalents = buildSet {
        add(toolName)
        val computed = mcpModelName(toolName)
        if (computed != toolName) add(computed)
        addAll(extraAliases)
    }
    val locked = isLockedDirect || equivalents.any(::isSystemRequiredDirectToolName)
    if (locked) {
        return if (fold) config else config.copy(
            foldedTools = config.foldedTools - equivalents,
            pinnedDirectTools = config.pinnedDirectTools - equivalents,
        )
    }
    return if (fold) {
        config.copy(
            foldedTools = (config.foldedTools - equivalents) + toolName,
            pinnedDirectTools = config.pinnedDirectTools - equivalents,
        )
    } else {
        config.copy(
            foldedTools = config.foldedTools - equivalents,
            pinnedDirectTools = if (config.useDefaultPreset) {
                (config.pinnedDirectTools - equivalents) + toolName
            } else {
                config.pinnedDirectTools - equivalents
            },
        )
    }
}

private fun compactOneLineDescription(tool: Tool): String {
    orbisLocalToolRemark(tool.name)?.let { remark ->
        return "${remark}。"
    }
    val raw = tool.description.trim().replace(Regex("\\s+"), " ")
    if (raw.isEmpty()) return tool.name
    val sentenceEnd = raw.indexOfAny(charArrayOf('。', '！', '!', '\n'))
    val first = if (sentenceEnd in 1..64) raw.substring(0, sentenceEnd + 1)
    else {
        val dot = raw.indexOf(". ")
        if (dot in 1..64) raw.substring(0, dot + 1) else raw.take(64).trimEnd()
    }
    return first
}

private fun compactSchemaNode(node: JsonObject): JsonObject = buildJsonObject {
    for ((key, value) in node) {
        if (key in setOf("description", "title", "examples", "\$comment")) continue
        when {
            key == "properties" && value is JsonObject -> put(key, buildJsonObject {
                for ((propName, propSchema) in value) {
                    put(propName, if (propSchema is JsonObject) compactSchemaNode(propSchema) else propSchema)
                }
            })
            key == "\$defs" && value is JsonObject -> put(key, buildJsonObject {
                for ((defName, defSchema) in value) {
                    put(defName, if (defSchema is JsonObject) compactSchemaNode(defSchema) else defSchema)
                }
            })
            (key == "items" || key == "additionalProperties") && value is JsonObject ->
                put(key, compactSchemaNode(value))
            (key == "anyOf" || key == "oneOf" || key == "allOf") && value is JsonArray ->
                put(key, JsonArray(value.map { if (it is JsonObject) compactSchemaNode(it) else it }))
            else -> put(key, value)
        }
    }
}

internal fun compactDirectToolForWire(tool: Tool): Tool {
    if (tool.name == DEFERRED_CALL_TOOL || tool.name == DISCOVERY_TOOL) return tool
    val compactDesc = compactOneLineDescription(tool)
    val origParams = tool.parameters
    return tool.copy(
        description = compactDesc,
        parameters = {
            when (val schema = origParams()) {
                is InputSchema.Obj -> InputSchema.Obj(
                    properties = buildJsonObject {
                        for ((propName, propSchema) in schema.properties) {
                            put(propName, if (propSchema is JsonObject) compactSchemaNode(propSchema) else propSchema)
                        }
                    },
                    required = schema.required,
                    defs = schema.defs?.let { defs ->
                        buildJsonObject {
                            for ((defName, defSchema) in defs) {
                                put(defName, if (defSchema is JsonObject) compactSchemaNode(defSchema) else defSchema)
                            }
                        }
                    },
                    schema = schema.schema,
                )
                else -> schema
            }
        },
    )
}

/** Whether an unresolved `orbis_tool_call` part is already waiting in history (e.g. approval resume). */
internal fun hasPendingDeferredProxyCall(messages: List<UIMessage>): Boolean =
    messages.any { msg ->
        msg.parts.any { part ->
            part is UIMessagePart.Tool && !part.isExecuted && part.toolName == DEFERRED_CALL_TOOL
        }
    }

/** Collect any unresolved tool call names already sitting in history so approval resume never loses a direct def. */
internal fun pendingDirectToolNames(messages: List<UIMessage>): Set<String> = buildSet {
    for (msg in messages) {
        for (part in msg.parts) {
            if (part is UIMessagePart.Tool && !part.isExecuted && part.toolName != DEFERRED_CALL_TOOL) {
                add(part.toolName)
            }
        }
    }
}

// Keep changing descriptions, defaults and examples out of the cached tool prefix.
private const val INDEX_LIMIT = 16_000
private val argumentKey = Regex("[\\p{L}\\p{N}_.-]{1,48}")

private fun toolGroup(tool: Tool): String {
    val name = tool.originalMcpName ?: tool.name
    if (name.startsWith("mcp__")) {
        val server = name.removePrefix("mcp__").substringBefore("__")
            .filter { it.isLetterOrDigit() || it in "_.- " }.trim().take(48)
        return "MCP $server".trimEnd()
    }
    return when {
        name.startsWith("cloud_") -> "云端 " + name.removePrefix("cloud_").substringBefore('_')
        name.startsWith("companion_") -> "陪伴"
        name.startsWith("orbis_gallery_") -> "番外/格子"
        name.startsWith("orbis_schedule_") -> "日程"
        name.startsWith("orbis_sentinel_") -> "本机哨兵"
        name.startsWith("workspace_") -> "工作区"
        name.endsWith("_lobby") || name.startsWith("orbis_game") || name.startsWith("orbis_soup") -> "游戏"
        else -> "内置与扩展"
    }
}

private fun Tool.argumentHint(): String {
    val schema = try {
        parameters() as? InputSchema.Obj
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        return ""
    }
    val keys = schema?.required.orEmpty()
    return when {
        keys.isEmpty() -> if (schema?.properties.isNullOrEmpty()) "()" else "(?)"
        keys.size > 6 || keys.any { !argumentKey.matches(it) } -> ""
        else -> "(${keys.sorted().joinToString(",")})"
    }
}

internal fun buildDeferredCatalogIndex(deferred: List<Tool>): String {
    if (deferred.isEmpty()) return ""
    val groups = deferred.sortedBy { it.name }.groupBy(::toolGroup).toSortedMap()
    fun render(format: (Tool) -> String) = groups.entries.joinToString("\n") { (label, tools) ->
        "$label(${tools.size}) " + tools.joinToString(" ", transform = format)
    }
    // For very large catalogues preserve exact names before spending space on signatures.
    val names = render { it.name }
    if (names.length > INDEX_LIMIT) {
        val end = names.lastIndexOfAny(charArrayOf(' ', '\n'), INDEX_LIMIT - 60)
        return names.take(end.coerceAtLeast(0)) + "\n其余工具可用 $DISCOVERY_TOOL(query=用途) 查找。"
    }
    var remaining = INDEX_LIMIT - names.length
    return render { tool ->
        val hint = tool.argumentHint()
        if (hint.length > remaining) tool.name else {
            remaining -= hint.length
            tool.name + hint
        }
    }
}

internal fun buildDeferredCallTool(deferred: List<Tool>): Tool {
    val index = buildDeferredCatalogIndex(deferred)
    val description = buildString {
        append("按目录调用工具。name 填完整工具名，arguments 填参数对象。已知用法可直接调用，沿用参数格式，按本次任务填值。")
        append("括号内列通用必填项，() 无参，(?) 表示按需填参。用 $DISCOVERY_TOOL(name=工具名) 查具体操作的参数。")
        if (index.isNotEmpty()) append("\n").append(index)
    }
    return Tool(
        name = DEFERRED_CALL_TOOL,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "目录或查询结果中的完整工具名，取括号前的部分。")
                    })
                    put("arguments", buildJsonObject {
                        put("type", "object")
                        put("description", "传给目标工具的参数 JSON 对象；无参数工具可传 {} 或省略。")
                    })
                },
                required = listOf("name"),
            )
        },
        execute = {
            agentReply(
                buildJsonObject {
                    put("ok", false)
                    put("code", "deferred_tool_not_resolved")
                    put("message", "未能定位目标工具，请先调用 $DISCOVERY_TOOL(query=关键词) 确认精确名称后再调用 $DEFERRED_CALL_TOOL。")
                }
            )
        },
    )
}

internal data class DeferredToolPartition(
    val advertised: List<Tool>,
    val deferred: List<Tool>,
    val fullCatalog: List<Tool>,
) {
    val deferredNames: Set<String> get() = deferred.mapTo(mutableSetOf()) { it.name }
}

internal fun partitionDeferredTools(
    allTools: List<Tool>,
    enabled: Boolean,
    pendingToolNames: Set<String> = emptySet(),
    forceIncludeProxy: Boolean = false,
    foldingConfig: OrbisToolFoldingConfig = OrbisToolFoldingConfig(),
    discoveryStore: OrbisToolDiscoveryStore? = null,
): DeferredToolPartition {
    val compactDirect = foldingConfig.compactDirectDescriptions
    fun finalizeDirect(base: List<Tool>, fullCatalog: List<Tool>, deferredNames: Set<String>): List<Tool> {
        val withDiscovery = refreshDiscovery(
            advertisedTools = base,
            fullCatalog = fullCatalog,
            deferredNames = deferredNames,
            discoveryStore = discoveryStore,
        )
        return if (compactDirect) withDiscovery.map(::compactDirectToolForWire) else withDiscovery
    }

    if (!enabled) {
        val refreshedFullCatalog = refreshDiscovery(
            advertisedTools = allTools,
            fullCatalog = allTools,
            deferredNames = emptySet(),
            discoveryStore = discoveryStore,
        )
        if (!forceIncludeProxy && !compactDirect) {
            return DeferredToolPartition(
                advertised = refreshedFullCatalog,
                deferred = emptyList(),
                fullCatalog = refreshedFullCatalog,
            )
        }
        val advertisedBase = buildList {
            addAll(refreshedFullCatalog.filterNot { it.name == DEFERRED_CALL_TOOL })
            if (compactDirect && none { it.name == DISCOVERY_TOOL }) {
                add(discoveryTool(catalog = { refreshedFullCatalog }, deferredNames = { emptySet() }, discoveryStore = discoveryStore))
            }
            if (forceIncludeProxy) {
                add(buildDeferredCallTool(emptyList()))
            }
        }
        return DeferredToolPartition(
            advertised = finalizeDirect(advertisedBase, refreshedFullCatalog, emptySet()),
            deferred = emptyList(),
            fullCatalog = refreshedFullCatalog,
        )
    }
    val selected = allTools.filter { it.isSelected() }
    val (direct, deferred) = selected.partition { !isToolFolded(it, foldingConfig, pendingToolNames) }
    if (deferred.isEmpty() && !forceIncludeProxy) {
        val refreshedFullCatalog = refreshDiscovery(
            advertisedTools = allTools,
            fullCatalog = allTools,
            deferredNames = emptySet(),
            discoveryStore = discoveryStore,
        )
        val advertisedBase = buildList {
            addAll(refreshedFullCatalog.filterNot { it.name == DEFERRED_CALL_TOOL })
            if (compactDirect && none { it.name == DISCOVERY_TOOL }) {
                add(discoveryTool(catalog = { refreshedFullCatalog }, deferredNames = { emptySet() }, discoveryStore = discoveryStore))
            }
        }
        return DeferredToolPartition(
            advertised = finalizeDirect(advertisedBase, refreshedFullCatalog, emptySet()),
            deferred = emptyList(),
            fullCatalog = refreshedFullCatalog,
        )
    }
    val deferredNames = deferred.mapTo(mutableSetOf()) { it.name }
    val fullCatalog = refreshDiscovery(
        advertisedTools = allTools,
        fullCatalog = allTools,
        deferredNames = deferredNames,
        discoveryStore = discoveryStore,
    )
    val hasDiscovery = direct.any { it.name == DISCOVERY_TOOL }
    val proxyTool = buildDeferredCallTool(deferred)
    val advertisedBase = buildList {
        addAll(direct.filterNot { it.name == DEFERRED_CALL_TOOL })
        if (!hasDiscovery) {
            add(discoveryTool(catalog = { fullCatalog }, deferredNames = { deferredNames }, discoveryStore = discoveryStore))
        }
        add(proxyTool)
    }
    val advertised = finalizeDirect(
        base = advertisedBase,
        fullCatalog = fullCatalog,
        deferredNames = deferredNames,
    )
    return DeferredToolPartition(
        advertised = advertised,
        deferred = deferred,
        fullCatalog = fullCatalog,
    )
}

internal sealed interface ResolvedToolInvocation {
    data class Target(
        val definition: Tool,
        val arguments: JsonElement,
        val isDeferredProxy: Boolean,
    ) : ResolvedToolInvocation

    data class ProxyError(
        val proxyDefinition: Tool,
        val errorJson: String,
    ) : ResolvedToolInvocation

    data object NotProvided : ResolvedToolInvocation
}

internal fun resolveEffectiveToolInvocation(
    toolCall: UIMessagePart.Tool,
    advertisedTools: List<Tool>,
    fullCatalog: List<Tool>,
    json: Json,
): ResolvedToolInvocation {
    val outerArgs = runCatching {
        json.parseToJsonElement(toolCall.input.ifBlank { "{}" })
    }.getOrNull()
    val advertisedDef = advertisedTools.firstOrNull { it.matchesMcpModelName(toolCall.toolName) }
    val proxyDefinition: Tool = if (advertisedDef == null) {
        if (toolCall.toolName == DEFERRED_CALL_TOOL && advertisedTools.isNotEmpty() && fullCatalog.isNotEmpty()) {
            // Symmetric rescue for historical in-context `orbis_tool_call` calls after folding is
            // turned off or switched to all-direct (`deferred.isEmpty()`): unwrap strictly against
            // this turn's authorized, selected `fullCatalog` without bypassing any host guardrails.
            buildDeferredCallTool(emptyList())
        } else {
            // When deferred folding is active, models that see exact signatures in `orbis_tool_call`'s
            // catalog may occasionally emit a direct tool call for an enabled folded tool. Resolve it
            // transparently against the assistant's own selected fullCatalog so all host approval,
            // boundary, and replay guardrails still run without returning a spurious tool_not_provided.
            val deferredActive = advertisedTools.any { it.name == DEFERRED_CALL_TOOL }
            val foldedDef = if (deferredActive && toolCall.toolName != DEFERRED_CALL_TOOL) {
                fullCatalog.firstOrNull {
                    it.name != DEFERRED_CALL_TOOL && it.isSelected() &&
                        (it.matchesMcpModelName(toolCall.toolName) || it.name == toolCall.toolName)
                }
            } else null
            return if (foldedDef != null) {
                ResolvedToolInvocation.Target(
                    definition = foldedDef,
                    arguments = outerArgs ?: toolCall.inputAsJson(),
                    isDeferredProxy = false,
                )
            } else {
                ResolvedToolInvocation.NotProvided
            }
        }
    } else if (advertisedDef.name != DEFERRED_CALL_TOOL) {
        // `orbis_tool_discover` is never wire-compacted and carries this turn's live discoveryStore
        // and deferredNames; always keep the refreshed advertised definition over any older copy.
        val canonicalDef = if (advertisedDef.name == DISCOVERY_TOOL) {
            advertisedDef
        } else {
            // Resolve the unabridged definition from fullCatalog so wire compaction never changes
            // approval fingerprints or strips schema metadata used by host execution checks.
            fullCatalog.firstOrNull {
                it.name != DEFERRED_CALL_TOOL && (it.matchesMcpModelName(advertisedDef.name) || it.name == advertisedDef.name)
            } ?: advertisedDef
        }
        return ResolvedToolInvocation.Target(
            definition = canonicalDef,
            arguments = outerArgs ?: toolCall.inputAsJson(),
            isDeferredProxy = false,
        )
    } else {
        advertisedDef
    }

    fun proxyErr(code: String, message: String) = ResolvedToolInvocation.ProxyError(
        proxyDefinition = proxyDefinition,
        errorJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
    )

    val obj = outerArgs as? JsonObject
        ?: return proxyErr("deferred_invalid_input", "请传入 JSON 对象，至少包含 name（目标工具名）和可选的 arguments 对象。")
    val unexpectedOuterKeys = obj.keys.filterNot { it == "name" || it == "arguments" }.sorted()
    if (unexpectedOuterKeys.isNotEmpty()) {
        return proxyErr(
            "deferred_unexpected_top_level_keys",
            "$DEFERRED_CALL_TOOL 顶层仅支持 name 和 arguments；请将多余参数 [${unexpectedOuterKeys.joinToString(", ")}] 移入 arguments 对象中。",
        )
    }
    val targetName = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    if (targetName.isEmpty()) {
        return proxyErr("deferred_name_required", "缺少目标工具名 name；请先调用 $DISCOVERY_TOOL(query=关键词) 查询准确名称。")
    }
    if (targetName == DEFERRED_CALL_TOOL) {
        return proxyErr("deferred_recursion_forbidden", "不能递归调用 $DEFERRED_CALL_TOOL。")
    }
    if (targetName == me.rerere.rikkahub.data.ai.compaction.COMPACT_TOOL_NAME) {
        return proxyErr("deferred_direct_only", "$targetName 工具请直接调用，不要通过 $DEFERRED_CALL_TOOL 代理。")
    }
    if (me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName(targetName)) {
        return proxyErr("deferred_private_tool_direct_only", "隐私室工具仅允许直接调用，不要通过 $DEFERRED_CALL_TOOL 代理。")
    }
    val rawTargetArgs = obj["arguments"]
    val targetArgs: JsonElement = when {
        rawTargetArgs == null || rawTargetArgs is JsonNull -> JsonObject(emptyMap())
        rawTargetArgs is JsonObject -> rawTargetArgs
        rawTargetArgs is JsonPrimitive && rawTargetArgs.isString -> {
            val trimmed = rawTargetArgs.content.trim()
            if (trimmed.isEmpty()) JsonObject(emptyMap())
            else runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                ?: return proxyErr("deferred_arguments_invalid", "arguments 须为 JSON 对象（例如 {\"key\":\"value\"}）。")
        }
        else -> return proxyErr("deferred_arguments_invalid", "arguments 须为 JSON 对象。")
    }

    val targetDef = fullCatalog.firstOrNull {
        it.name != DEFERRED_CALL_TOOL && (advertisedDef != null || it.isSelected()) &&
            (it.matchesMcpModelName(targetName) || it.name == targetName)
    } ?: return proxyErr(
        "deferred_tool_not_found",
        if (targetName.any { it == ',' || it == '，' || it == '、' || it.isWhitespace() }) {
            "name 每次仅支持单个精确工具名（当前收到「$targetName」）；批量查询参数请改用 $DISCOVERY_TOOL(names=[...])，执行时逐个调用 $DEFERRED_CALL_TOOL。"
        } else {
            "未在当前助手目录中找到工具「$targetName」；请先调用 $DISCOVERY_TOOL(query=关键词) 或 $DISCOVERY_TOOL(names=[...]) 核对准确工具名。"
        },
    )

    if (targetDef.requiresStDirectCall()) {
        return proxyErr("deferred_direct_only", "请用原参数直接调用 ${targetDef.name}。")
    }

    return ResolvedToolInvocation.Target(
        definition = targetDef,
        arguments = targetArgs,
        isDeferredProxy = true,
    )
}

/**
 * Resolves the authoritative tool definition for an explicit human approval decision.
 * Mirrors GenerationLoop's deferred-proxy & MCP alias resolution so approving a folded
 * `orbis_tool_call(...)` or MCP alias never degrades into `tool_approval_context_changed`.
 */
internal fun resolveToolDefinitionForApproval(
    pending: UIMessagePart.Tool,
    fullCatalog: List<Tool>,
    deferLowFrequencyTools: Boolean,
    foldingConfig: OrbisToolFoldingConfig = OrbisToolFoldingConfig(),
    json: Json,
): Tool? {
    val partition = partitionDeferredTools(
        allTools = fullCatalog,
        enabled = deferLowFrequencyTools,
        pendingToolNames = if (pending.toolName != DEFERRED_CALL_TOOL) setOf(pending.toolName) else emptySet(),
        forceIncludeProxy = pending.toolName == DEFERRED_CALL_TOOL,
        foldingConfig = foldingConfig,
    )
    val resolved = resolveEffectiveToolInvocation(
        toolCall = pending,
        advertisedTools = partition.advertised,
        fullCatalog = partition.fullCatalog,
        json = json,
    )
    return (resolved as? ResolvedToolInvocation.Target)?.definition
}
