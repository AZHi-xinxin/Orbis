package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.data.ai.hostToolFailure
import me.rerere.rikkahub.data.model.resolveClearedToolOutcome
import me.rerere.rikkahub.data.orbis.agentwork.DEFERRED_CALL_TOOL
import me.rerere.rikkahub.data.orbis.agentwork.DISCOVERY_TOOL
import me.rerere.rikkahub.data.orbis.agentwork.orbisLocalToolRemark
import me.rerere.rikkahub.data.orbis.privateroom.PRIVATE_ROOM_CONTENT_HIDDEN
import me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/**
 * Pure client-side presentation helpers for folded tool cards (`orbis_tool_call` / `orbis_tool_discover`).
 * Reads only existing tool call arguments/results in UI; never modifies model tool schemas or prompt cache.
 */
internal fun resolveFriendlyDeferredToolName(rawName: String): String {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return "折叠工具"
    if (isPrivateRoomToolName(trimmed)) return PRIVATE_ROOM_CONTENT_HIDDEN
    orbisLocalToolRemark(trimmed)?.takeIf { it.isNotBlank() }?.let { return it }
    if (trimmed.startsWith("mcp__")) {
        val rest = trimmed.removePrefix("mcp__")
        val sep = rest.indexOf("__")
        if (sep in 1 until rest.length - 2) {
            val server = rest.substring(0, sep).trim()
            val tool = rest.substring(sep + 2).trim()
            if (server.isNotEmpty() && tool.isNotEmpty()) return "$server · $tool"
        }
    }
    return trimmed
}

internal fun resolveToolStepStatusBadge(context: ToolUIContext): String {
    if (context.tool.isPending) return "待确认"
    if (context.loading || !context.tool.isExecuted) return ""
    if (context.tool.hostToolFailure() != null) return "✗"
    return when (resolveClearedToolOutcome(context.tool)) {
        "已拒绝" -> "⊘"
        "失败", "未执行", "已中断" -> "✗"
        "成功", "已完成" -> "✓"
        else -> ""
    }
}

internal fun formatDeferredToolCallTitle(context: ToolUIContext): String {
    val targetName = context.arguments.getStringContent("name")?.trim().orEmpty()
    if (targetName.isNotEmpty() && isPrivateRoomToolName(targetName)) {
        return PRIVATE_ROOM_CONTENT_HIDDEN
    }
    val friendly = resolveFriendlyDeferredToolName(targetName)
    return when (val badge = resolveToolStepStatusBadge(context)) {
        "" -> "调用工具 · $friendly"
        "待确认" -> "待确认 · $friendly"
        "⊘" -> "⊘ 已拒绝 · $friendly"
        "✗" -> "✗ 调用失败 · $friendly"
        else -> "$badge 调用工具 · $friendly"
    }
}

internal fun formatDeferredToolDiscoverTitle(context: ToolUIContext): String {
    val argsObj = context.arguments.jsonObjectOrNull
    val aliasAction = argsObj?.getStringContent("alias_action")?.trim().orEmpty()
    val aliasTool = argsObj?.getStringContent("alias_tool")?.trim().orEmpty()
    val recent = argsObj?.get("recent")?.jsonPrimitiveOrNull?.booleanOrNull == true
    val names = (argsObj?.get("names") as? JsonArray)
        ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        .orEmpty()
    val singleName = argsObj?.getStringContent("name")?.trim().orEmpty()
    val query = argsObj?.getStringContent("query")?.trim().orEmpty()
    val category = argsObj?.getStringContent("category")?.trim().orEmpty()

    val base = when {
        aliasAction.isNotEmpty() -> {
            val actionLabel = when (aliasAction) {
                "list" -> "查看工具别名"
                "set" -> "保存工具别名"
                "remove" -> "清除工具别名"
                else -> "管理工具别名"
            }
            if (aliasTool.isNotEmpty()) "$actionLabel · ${resolveFriendlyDeferredToolName(aliasTool)}" else actionLabel
        }
        recent -> {
            val filter = listOf(category, query).filter { it.isNotEmpty() }.joinToString(" / ")
            if (filter.isNotEmpty()) "查常用工具 · $filter" else "查最近常用工具"
        }
        names.isNotEmpty() -> {
            val preview = names.take(2).joinToString("、") { resolveFriendlyDeferredToolName(it) }
            if (names.size > 2) "批量查参数 · $preview 等${names.size}个" else "批量查参数 · $preview"
        }
        singleName.isNotEmpty() -> "查工具参数 · ${resolveFriendlyDeferredToolName(singleName)}"
        category.isNotEmpty() && query.isNotEmpty() -> "查找工具 · $category / $query"
        query.isNotEmpty() -> "查找工具 · $query"
        category.isNotEmpty() -> "浏览分类 · $category"
        else -> "浏览工具目录"
    }

    val resultObj = context.content?.jsonObjectOrNull
    val hitCount = resultObj?.get("matches")?.jsonPrimitiveOrNull?.intOrNull
        ?: resultObj?.get("count")?.jsonPrimitiveOrNull?.intOrNull
    val countSuffix = if (hitCount != null && aliasAction != "set" && aliasAction != "remove") "（${hitCount}项）" else ""

    return when (val badge = resolveToolStepStatusBadge(context)) {
        "" -> base
        "待确认" -> "待确认 · $base"
        "⊘" -> "⊘ $base"
        "✗" -> "✗ $base"
        else -> "$badge $base$countSuffix"
    }
}

internal object DeferredToolCallUI : ToolUIRenderer {
    override val toolName: String = DEFERRED_CALL_TOOL

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Tools

    @Composable
    override fun title(context: ToolUIContext): String = formatDeferredToolCallTitle(context)
}

internal object DeferredToolDiscoverUI : ToolUIRenderer {
    override val toolName: String = DISCOVERY_TOOL

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Search01

    @Composable
    override fun title(context: ToolUIContext): String = formatDeferredToolDiscoverTitle(context)
}
