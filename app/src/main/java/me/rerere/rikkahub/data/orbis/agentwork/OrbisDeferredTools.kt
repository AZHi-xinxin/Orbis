package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.matchesMcpModelName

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

private val CORE_DIRECT_TOOL_NAMES = setOf(
    // Discovery, proxy, tasks, self-check & help
    DISCOVERY_TOOL,
    DEFERRED_CALL_TOOL,
    TASK_TOOL,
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
    "orbis_memory",
    "orbis_list_current_images",
    "orbis_recall_message",
    "orbis_current_history",
    "recent_chats",
    "conversation_search",
    "conversation_read",
    // Daily companion interaction, search, time & core sentinels
    "orbis_body",
    "orbis_desire",
    "orbis_photo_wall",
    "orbis_stickers",
    "orbis_voice_note",
    "orbis_music",
    "search_web",
    "scrape_web",
    "get_time_info",
    "orbis_sentinel_list",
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
    "orbis_model_timeline",
)

internal fun isCoreDirectTool(tool: Tool, pendingToolNames: Set<String> = emptySet()): Boolean {
    if (tool.name in CORE_DIRECT_TOOL_NAMES) return true
    if (me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName(tool.name)) return true
    if (pendingToolNames.any { tool.matchesMcpModelName(it) || tool.name == it }) return true
    // Always keep StillerBrain gateway/MCP memory tools directly advertised so ST stays 1-hop fast.
    if (tool.name.startsWith("mcp__StillerBrain__", ignoreCase = true)) return true
    if (tool.hostApproval?.label?.startsWith("MCP StillerBrain", ignoreCase = true) == true) return true
    return false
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

/**
 * Deterministic, compact directory of folded tool groups embedded inside `orbis_tool_call`'s description.
 * Strictly sorted so the wire tool schema stays byte-identical across turns (zero cache invalidation).
 */
internal fun buildDeferredCatalogIndex(deferred: List<Tool>): String {
    if (deferred.isEmpty()) return ""
    val mcpGroups = sortedMapOf<String, Int>(String.CASE_INSENSITIVE_ORDER)
    val cloudGroups = sortedMapOf<String, Int>(String.CASE_INSENSITIVE_ORDER)
    var companionCount = 0
    val builtinGroups = sortedMapOf<String, Int>()

    for (tool in deferred) {
        val label = tool.hostApproval?.label.orEmpty()
        val rawName = tool.name
        when {
            label.startsWith("MCP ") && " · " in label -> {
                val server = label.removePrefix("MCP ").substringBefore(" · ").trim().ifBlank { "MCP" }
                mcpGroups[server] = (mcpGroups[server] ?: 0) + 1
            }
            rawName.startsWith("mcp__") -> {
                val server = rawName.removePrefix("mcp__").substringBefore("__").ifBlank { "MCP" }
                mcpGroups[server] = (mcpGroups[server] ?: 0) + 1
            }
            rawName.startsWith("cloud_") -> {
                val parts = rawName.split("_")
                val family = if (parts.size >= 2) "cloud_${parts[1]}" else "cloud"
                cloudGroups[family] = (cloudGroups[family] ?: 0) + 1
            }
            rawName.startsWith("companion_") -> companionCount++
            rawName.startsWith("orbis_gallery_") -> builtinGroups["番外/格子"] = (builtinGroups["番外/格子"] ?: 0) + 1
            rawName.startsWith("orbis_private_room_") -> builtinGroups["隐私室"] = (builtinGroups["隐私室"] ?: 0) + 1
            rawName.startsWith("orbis_schedule_") -> builtinGroups["日程"] = (builtinGroups["日程"] ?: 0) + 1
            rawName.startsWith("orbis_sentinel_") -> builtinGroups["本机哨兵"] = (builtinGroups["本机哨兵"] ?: 0) + 1
            rawName.startsWith("workspace_") -> builtinGroups["工作区"] = (builtinGroups["工作区"] ?: 0) + 1
            rawName.endsWith("_lobby") || rawName.startsWith("orbis_game") || rawName.startsWith("orbis_soup") ->
                builtinGroups["桌游与小游戏"] = (builtinGroups["桌游与小游戏"] ?: 0) + 1
            else -> builtinGroups["其他内置与插件"] = (builtinGroups["其他内置与插件"] ?: 0) + 1
        }
    }

    val sections = buildList {
        if (mcpGroups.isNotEmpty()) {
            add("MCP[" + mcpGroups.entries.joinToString(", ") { "${it.key}(${it.value})" } + "]")
        }
        if (cloudGroups.isNotEmpty()) {
            add("云工具[" + cloudGroups.entries.joinToString(", ") { "${it.key}(${it.value})" } + "]")
        }
        if (companionCount > 0) {
            add("陪伴桥接[companion($companionCount)]")
        }
        if (builtinGroups.isNotEmpty()) {
            add("内置扩展[" + builtinGroups.entries.joinToString(", ") { "${it.key}(${it.value})" } + "]")
        }
    }
    return "已按需收纳 ${deferred.size} 个可用工具（全部保持开启可用）：" + sections.joinToString("；")
}

internal fun buildDeferredCallTool(deferred: List<Tool>): Tool {
    val index = buildDeferredCatalogIndex(deferred)
    val description = buildString {
        append("按名称调用已按需收纳的真实宿主/MCP/云端工具。")
        append("使用步骤：1) 若不确定精确工具名或参数，先调用 $DISCOVERY_TOOL(query=关键词 或 name=工具名) 获取完整参数定义；")
        append("2) 调用本工具传入 name 与 arguments 即可直接执行（同样支持审批与回执，无需请人类重新开启工具）。")
        if (index.isNotEmpty()) {
            append("\n")
            append(index)
        }
    }
    return Tool(
        name = DEFERRED_CALL_TOOL,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "目标工具的精确名称（来自 $DISCOVERY_TOOL 返回的 name）。")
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
): DeferredToolPartition {
    if (!enabled) {
        if (!forceIncludeProxy) {
            return DeferredToolPartition(
                advertised = refreshDiscovery(allTools),
                deferred = emptyList(),
                fullCatalog = allTools,
            )
        }
        val proxyTool = buildDeferredCallTool(emptyList())
        val advertisedBase = buildList {
            addAll(allTools.filterNot { it.name == DEFERRED_CALL_TOOL })
            add(proxyTool)
        }
        return DeferredToolPartition(
            advertised = refreshDiscovery(advertisedBase, allTools, emptySet()),
            deferred = emptyList(),
            fullCatalog = allTools,
        )
    }
    val selected = allTools.filter { it.isSelected() }
    val (direct, deferred) = selected.partition { isCoreDirectTool(it, pendingToolNames) }
    if (deferred.isEmpty() && !forceIncludeProxy) {
        return DeferredToolPartition(
            advertised = refreshDiscovery(allTools),
            deferred = emptyList(),
            fullCatalog = allTools,
        )
    }
    val deferredNames = deferred.mapTo(mutableSetOf()) { it.name }
    val hasDiscovery = direct.any { it.name == DISCOVERY_TOOL }
    val proxyTool = buildDeferredCallTool(deferred)
    val fullCatalog = allTools
    val advertisedBase = buildList {
        addAll(direct.filterNot { it.name == DEFERRED_CALL_TOOL })
        if (!hasDiscovery) {
            add(discoveryTool(catalog = { fullCatalog }, deferredNames = { deferredNames }))
        }
        add(proxyTool)
    }
    val advertised = refreshDiscovery(
        advertisedTools = advertisedBase,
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
    val advertisedDef = advertisedTools.firstOrNull { it.matchesMcpModelName(toolCall.toolName) }
        ?: return ResolvedToolInvocation.NotProvided
    val outerArgs = runCatching {
        json.parseToJsonElement(toolCall.input.ifBlank { "{}" })
    }.getOrNull()

    if (advertisedDef.name != DEFERRED_CALL_TOOL) {
        return ResolvedToolInvocation.Target(
            definition = advertisedDef,
            arguments = outerArgs ?: toolCall.inputAsJson(),
            isDeferredProxy = false,
        )
    }

    fun proxyErr(code: String, message: String) = ResolvedToolInvocation.ProxyError(
        proxyDefinition = advertisedDef,
        errorJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
    )

    val obj = outerArgs as? JsonObject
        ?: return proxyErr("deferred_invalid_input", "请传入 JSON 对象，至少包含 name（目标工具名）和可选的 arguments 对象。")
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
        it.name != DEFERRED_CALL_TOOL && (it.matchesMcpModelName(targetName) || it.name == targetName)
    } ?: return proxyErr(
        "deferred_tool_not_found",
        "未在当前助手目录中找到工具「$targetName」；请先调用 $DISCOVERY_TOOL(query=关键词) 核对准确工具名。",
    )

    return ResolvedToolInvocation.Target(
        definition = targetDef,
        arguments = targetArgs,
        isDeferredProxy = true,
    )
}
