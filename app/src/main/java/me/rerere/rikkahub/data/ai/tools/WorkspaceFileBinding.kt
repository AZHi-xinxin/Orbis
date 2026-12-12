package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart

private val workspaceReceiptId = Regex("[A-Za-z0-9_-]{1,128}")
private val workspaceReceiptAssistantId = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** Read the workspace captured by the executing host, including legacy unscoped bindings. */
internal fun workspaceIdFromToolBinding(tool: UIMessagePart.Tool): String? {
    if (tool.toolName !in setOf("workspace_write_file", "workspace_edit_file")) return null
    val fields = tool.hostApproval?.stableId?.split(':') ?: return null
    val workspace = when {
        fields.size == 3 && fields[0] == "workspace" -> fields[1]
        fields.size == 4 && workspaceReceiptAssistantId.matches(fields[0]) && fields[1] == "workspace" -> fields[2]
        else -> return null
    }
    return workspace.takeIf { fields.last() == tool.toolName && workspaceReceiptId.matches(it) }
}
