package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository

/**
 * Workspace 系统提示注入转换器
 *
 * 当助手绑定了一个 shell 已就绪的 workspace 时, 在系统提示词中追加一段引导,
 * 让模型了解 workspace 环境与 workspace_* 工具的使用方式。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString() ?: return messages
        val workspace = workspaceRepository.getById(workspaceId) ?: return messages
        val prompt = buildWorkspacePrompt(workspace, ctx.workspaceCwd)

        // 追加到第一条 system 消息; 若不存在则插入一条
        val systemIndex = messages.indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            messages.toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + messages
        }
    }
}

private fun buildWorkspacePrompt(workspace: WorkspaceEntity, cwd: String? = null): String = buildString {
    appendLine("<workspace>")
    appendLine("当前工作区：\"${workspace.name}\"，文件跨轮保留。")
    appendLine("- `/workspace` 是工作文件目录；工作区工具使用绝对路径，如 `/workspace/notes.md`。")
    appendLine("- `workspace_read_file` 分段读取 UTF-8 文字，默认65536字节，最多262144字节。用返回的 next_offset_bytes 和 file_revision 继续读取；offset 位于 UTF-8 字符边界。")
    appendLine("- `workspace_write_file` / `workspace_edit_file` 原子写入或精确编辑文件，最多8 MiB。")
    appendLine("- 输出单独文件时，用 `workspace_write_file` 写入 `/workspace/文件名.扩展名`；写好后可在聊天文件卡片中导出保存或分享。")
    appendLine("- `workspace_shell` 使用已安装且兼容的 PRoot 运行环境，当前安装状态：${workspace.shellStatus}。")
    appendLine("- `/skills/<skill-name>/` 存放技能的 `SKILL.md` 及参考文件。先读取 `SKILL.md`，再按技能说明使用。")
    appendLine("- `/upload` 提供上传文件的只读副本。需要编辑时，可复制到 `/workspace` 后修改。")
    if (!cwd.isNullOrBlank()) {
        appendLine("- 当前目录：`$cwd`，用于文件操作和 shell 命令。")
    }
    append("</workspace>")
}

private fun UIMessage.appendText(extra: String): UIMessage {
    val updatedParts = parts.toMutableList()
    val firstTextIndex = updatedParts.indexOfFirst { it is UIMessagePart.Text }
    if (firstTextIndex >= 0) {
        val text = updatedParts[firstTextIndex] as UIMessagePart.Text
        updatedParts[firstTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}
