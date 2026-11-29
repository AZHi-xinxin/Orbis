package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint

/** Bind one tool to its destination/auth/schema, not to unrelated tools or its display title. */
internal fun mcpApprovalRevision(server: McpServerConfig, tool: McpTool, suffix: String = ""): String {
    val scoped = server.clone(commonOptions = server.commonOptions.copy(tools = listOf(tool), displayName = ""))
    return approvalFingerprint("mcp-tool-v2\n${Json.encodeToString<McpServerConfig>(scoped)}$suffix")
}

internal fun mcpApprovalCurrent(server: McpServerConfig, tool: McpTool, live: McpServerConfig?): Boolean {
    if (live == null || !live.commonOptions.enable) return false
    val currentTool = live.commonOptions.tools.singleOrNull { it.name == tool.name && it.enable } ?: return false
    // listTools may refresh provider metadata while a generation uses its frozen catalog.
    // This checks the live destination and user settings, not the provider's help/schema.
    // Keep the complete revision above for explicit grants to a particular tool contract.
    return mcpApprovalRevision(server, tool.copy(description = null, inputSchema = null)) ==
        mcpApprovalRevision(live, currentTool.copy(description = null, inputSchema = null))
}
