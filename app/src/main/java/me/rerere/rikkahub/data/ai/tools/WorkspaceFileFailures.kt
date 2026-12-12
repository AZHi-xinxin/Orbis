package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.HostUserAddress

/** Keep stable machine codes, including digits in utf8, without returning raw exception details. */
internal fun workspaceFailureCode(toolName: String, failure: Exception): String {
    if (toolName == "workspace_shell") return "workspace_shell_unavailable"
    if (failure is WorkspaceEditMatchException) return when (failure.failure) {
        WorkspaceEditMatchFailure.NOT_FOUND -> "workspace_edit_text_not_found"
        WorkspaceEditMatchFailure.AMBIGUOUS -> "workspace_edit_text_ambiguous"
    }
    return failure.message?.takeIf { it.matches(Regex("workspace_[a-z0-9_]+")) }
        ?: "workspace_file_io_failed"
}

/** False only for known rejection paths; an unknown receipt never promises no write occurred. */
internal fun workspaceFailureExecutionPerformed(code: String): Boolean? = if (code in setOf(
    "workspace_file_not_found", "workspace_file_access_denied", "workspace_upload_read_only",
    "workspace_path_denied", "workspace_write_text_required", "workspace_edit_old_text_required",
    "workspace_edit_new_text_required", "workspace_edit_text_not_found", "workspace_edit_text_ambiguous",
)) false else null

internal fun workspaceFailureHint(code: String, address: HostUserAddress = HostUserAddress()): String = address.template(when (code) {
    "workspace_write_text_required" -> "缺少写入内容参数 text（不是 content）；本次未执行文件写入。请按工具定义补齐参数。"
    "workspace_edit_old_text_required" -> "缺少原文参数 old_text，或其内容为空；本次未执行文件修改。请先读取原文，再提供要替换的非空片段。"
    "workspace_edit_text_not_found" -> "当前文件中没有找到 old_text（已尝试原有空白容错匹配）；本次未写入文件。请重新读取目标，从返回原文复制要修改的片段，不要原样重试。"
    "workspace_edit_text_ambiguous" -> "old_text 匹配了多处，本次未写入文件。请补充上下文以唯一定位；仅在确实需要修改所有匹配处时使用 replace_all=true。"
    "workspace_edit_new_text_required" -> "缺少替换内容参数 new_text；本次未执行文件修改。若要删除匹配片段，new_text 应显式传空字符串。"
    "workspace_shell_unavailable" -> "当前环境无法运行工作区 Linux 命令。请使用独立文件工具；不会降级到宿主 shell，不要自动重试命令。"
    "workspace_file_too_large_use_byte_chunks" -> "文件超过整文件读取上限；请用 workspace_read_file 的 offset_bytes / max_bytes 按块读取。"
    "workspace_invalid_byte_range", "workspace_invalid_offset", "workspace_invalid_chunk_size", "workspace_offset_past_eof" -> "字节范围无效。offset_bytes 必须在文件内（含EOF），max_bytes 必须为4到262144。"
    "workspace_offset_not_utf8_boundary" -> "偏移落在UTF-8字符中间；请使用上次返回的 next_offset_bytes。"
    "workspace_file_changed" -> "文件已变化，本次未获得稳定结果。先核对文件版本，不要自动重复写入。"
    "workspace_file_not_found" -> "文件或父目录不存在。技能文件请先用orbis_skill_register(operation=list)核对真实path，不能把/workspace目录猜成/skills。"
    "workspace_file_access_denied" -> "系统拒绝访问该文件。可用workspace_request_write_access申请本次修改，由人类在聊天中确认；系统自身不可写的位置仍需更换目录。"
    "workspace_upload_read_only" -> "上传区默认只读。需要修改时调用workspace_request_write_access，带上path和本次修改内容，人类在聊天里同意后即可执行。"
    "workspace_path_denied", "workspace_target_not_regular" -> "路径不允许访问：只允许绑定工作区映射的普通文件，拒绝路径穿越、符号链接和特殊文件。"
    "workspace_file_exists" -> "文件已存在；overwrite=false 禁止覆盖。"
    "workspace_atomic_create_unavailable" -> "当前系统不支持安全的原子非覆盖创建；本次不会改用可能覆盖其他文件的方法。请保留原文件，等待兼容性修复。"
    "workspace_write_too_large" -> "一次写入或编辑最多8 MiB。原文件不会被拆分或截断。"
    "workspace_write_committed_verification_unknown" -> "写入已经提交，但后续核验未完成；文件可能已经保存。请先读取目标核对，禁止自动重写。"
    else -> "文件工具未取得可靠成功回执。请检查路径或当前系统的安全文件能力；若是写入或修改，先核对文件，不要自动重试。"
})
