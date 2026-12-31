package me.rerere.workspace

import java.io.File
import java.io.IOException

data class WorkspaceBindMount(
    val source: File,
    val target: String,
) {
    init {
        require(target.startsWith("/")) { "Bind mount target must be absolute: $target" }
    }
}

class ProotShellRunner(
    private val nativeLibraryDir: File,
    private val patcher: RootfsPatcher = RootfsPatcher(),
    private val nameserversProvider: () -> List<String> = { emptyList() },
) : WorkspaceShellRunner {
    override fun startProcess(context: WorkspaceShellContext): Process {
        check(context.linuxDir.hasUsableRootfs()) { "workspace_rootfs_missing" }
        val proot = File(nativeLibraryDir, PROOT_EXEC)
        val loader = File(nativeLibraryDir, PROOT_LOADER)
        check(proot.isFile && loader.isFile) { "workspace_proot_missing" }
        context.tempDir.mkdirs()
        patcher.patch(context.linuxDir, RootfsPatchOptions(nameservers = nameserversProvider()))
        return WorkspaceSessionProcess.start(buildCommand(context, proot), context.filesDir, mapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to context.tempDir.absolutePath,
            "TMPDIR" to context.tempDir.absolutePath,
        ))
    }

    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        if (!context.linuxDir.hasUsableRootfs()) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "Rootfs is not installed",
                capabilityError = "workspace_rootfs_missing",
            )
        }

        val proot = File(nativeLibraryDir, PROOT_EXEC)
        val loader = File(nativeLibraryDir, PROOT_LOADER)
        if (!proot.isFile) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "proot executable not found: ${proot.absolutePath}",
                capabilityError = "workspace_proot_missing",
            )
        }
        if (!loader.isFile) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "proot loader not found: ${loader.absolutePath}",
                capabilityError = "workspace_proot_missing",
            )
        }

        context.tempDir.mkdirs()
        patcher.patch(context.linuxDir, RootfsPatchOptions(nameservers = nameserversProvider()))
        val process = try { ProcessBuilder(buildCommand(context, proot))
            .directory(context.filesDir)
            .redirectErrorStream(false)
            .apply {
                environment()["PROOT_LOADER"] = loader.absolutePath
                environment()["PROOT_TMP_DIR"] = context.tempDir.absolutePath
                environment()["TMPDIR"] = context.tempDir.absolutePath
            }
            .start() } catch (_: IOException) {
                return WorkspaceCommandResult(127, "", "当前环境无法启动 PRoot；原生文件工具不依赖此运行时。",
                    capabilityError = "workspace_proot_start_failed")
            }

        return classifyWorkspaceShellResult(process.readResult(context.timeoutMillis, context.stdin))
    }

    private fun buildCommand(
        context: WorkspaceShellContext,
        proot: File,
    ): List<String> {
        val command = mutableListOf(
            proot.absolutePath,
            "--root-id",
            "--link2symlink",
            "--kill-on-exit",
            "-r",
            context.linuxDir.absolutePath,
            "-w",
            context.prootCwd(),
            "-b",
            "${context.filesDir.absolutePath}:$WORKSPACE_DIR",
        )

        context.bindMounts.forEach { mount ->
            if (mount.source.exists()) {
                command += "-b"
                command += "${mount.source.absolutePath}:${mount.target.trimEnd('/')}"
            }
        }

        WorkspaceManager.KERNEL_FS_MOUNTS.forEach { path ->
            if (File(path).exists()) {
                command += "-b"
                command += path
            }
        }

        command += listOf(
            "/usr/bin/env",
            "-i",
            "HOME=/root",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            // 非交互执行约定, 抑制各类 CLI 的交互行为 (确认提示/分页器/颜色转义)
            "CI=true",
            "NO_COLOR=1",
            "PAGER=cat",
            "/bin/bash",
            "-l",
            "-c",
            // 命令通过位置参数传入, 避免任何转义; eval "$2" 对命令文本只求值一次, 等价于 bash -c "$cmd"
            "cd -- \"\$1\" && eval \"\$2\"",
            "rikkahub",
            context.prootCwd(),
            context.command,
        )
        return command
    }

    private fun WorkspaceShellContext.prootCwd(): String {
        val normalized = cwd.trim().trim('/')
        return if (normalized.isBlank()) {
            WORKSPACE_DIR
        } else {
            "$WORKSPACE_DIR/$normalized"
        }
    }

    private fun File.hasUsableRootfs(): Boolean =
        isDirectory && File(this, "bin/sh").isFile

    private companion object {
        private const val PROOT_EXEC = "libproot_exec.so"
        private const val PROOT_LOADER = "libproot_loader.so"
        private val WORKSPACE_DIR = WorkspaceManager.ROOTFS_WORKSPACE_DIR
    }
}

/** Diagnose the existing result, never probe/replay a user command or run a host shell. */
internal fun classifyWorkspaceShellResult(result: WorkspaceCommandResult): WorkspaceCommandResult {
    val unsupportedCwd = result.exitCode != 0 && !result.timedOut &&
        result.stderr.contains("Function not implemented", ignoreCase = true) &&
        listOf("getcwd", "chdir", "cd:").any { result.stderr.contains(it, ignoreCase = true) }
    return if (unsupportedCwd) result.copy(capabilityError = "workspace_proot_cwd_unsupported") else result
}
