package me.rerere.rikkahub.data.orbis.integration

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceShellHealth.Status

/** Requested diagnostics only; never installs Linux, grants approval or executes a command. */
internal fun workspaceReadiness(
    workspace: WorkspaceEntity?,
    rootfsInstalled: Boolean,
    address: HostUserAddress = HostUserAddress(),
    runtime: Status = Status.UNCHECKED,
): JsonObject = buildJsonObject {
    val installed = workspace?.shellStatus == WorkspaceShellStatus.READY.name && rootfsInstalled
    val observed = if (installed) runtime else Status.UNCHECKED
    val ready = installed && observed == Status.STARTED
    put("ok", true)
    put("workspace_id", workspace?.id?.let(::JsonPrimitive) ?: JsonNull)
    put("workspace_name", workspace?.name?.take(160)?.let(::JsonPrimitive) ?: JsonNull)
    put("shell_status", workspace?.shellStatus ?: "unbound")
    put("rootfs_installed", rootfsInstalled)
    put("shell_ready", ready)
    put("shell_runtime", observed.name.lowercase())
    observed.error?.let { put("capability_code", it) }
    put("execution_performed", false)
    put("guide", "orbis_help(topic=guide, chapter=workspace_setup)")
    put("next_steps", when {
        workspace == null -> "先调用 orbis_configure(action=workspace_prepare) 创建并绑定自己的工作区，再查询 workspace_status。"
        observed == Status.CWD_UNSUPPORTED -> "Rootfs 已安装。上次启动 Linux 时读取或切换工作目录失败。可以继续用原生文件工具。请提供系统版本和运行 Orbis 的环境名称及版本。"
        observed.error != null -> "Rootfs 已安装，最近一次启动 PRoot 失败。可继续使用原生文件工具，并反馈上面的错误码。"
        installed -> (if (ready) "本次打开应用后已有命令执行成功。" else "Rootfs 已安装，运行情况待确认。可用 workspace_shell 执行 pwd 核对工作目录，再查状态。") +
            "出现确认框时说明命令用途，由${address.human}选择允许一次或记住授权。"
        workspace.shellStatus == WorkspaceShellStatus.INSTALLING.name -> "正在安装，请等待完成；不要重复点击或重新安装。完成后再查询 workspace_status。"
        else -> "请${address.human}点右下角北斗导航 → 工具娱乐 → 工作区 → 名称与 workspace_name 相同的工作区 → 启用 Shell → 安装 Rootfs。等 Shell 状态显示「就绪」、按钮变为「重新安装 Rootfs」后回来告诉你，再查询 workspace_status。已有文件时不要为了排障直接重新安装。"
    })
    put("permissions", buildJsonObject {
        put("shell_requires_approval", workspace?.toolApprovalOverrides()?.get("workspace_shell") ?: true)
        put("note", "需要审批不等于功能关闭；不要让${address.user}一律打开所有权限。")
    })
}
