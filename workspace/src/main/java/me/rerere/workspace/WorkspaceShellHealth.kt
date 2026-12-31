package me.rerere.workspace

/** Last confirmed result in this process. Keep neither commands nor their output. */
class WorkspaceShellHealth {
    enum class Status(val error: String? = null) {
        UNCHECKED, STARTED,
        CWD_UNSUPPORTED("workspace_proot_cwd_unsupported"),
        PROOT_MISSING("workspace_proot_missing"),
        START_FAILED("workspace_proot_start_failed"),
    }

    private class Record(var status: Status = Status.UNCHECKED, var latest: Long = 0)
    private val records = mutableMapOf<String, Record>()
    private var sequence = 0L

    @Synchronized fun status(root: String): Status = records[root]?.status ?: Status.UNCHECKED
    @Synchronized fun reset(root: String) { records.remove(root) }

    /** A late exit from an older session must not clear a more recent startup error. */
    @Synchronized fun begin(root: String): (WorkspaceCommandResult) -> Unit {
        val record = records.getOrPut(root) { Record() }
        val start = ++sequence
        return report@{ result ->
            if (result.timedOut) return@report
            val observed = when {
                result.exitCode == 0 && result.capabilityError == null -> Status.STARTED
                result.capabilityError == Status.PROOT_MISSING.error -> Status.PROOT_MISSING
                result.capabilityError == Status.START_FAILED.error -> Status.START_FAILED
                result.exitCode == 1 && isStartupCwdFailure(result.stderr) -> Status.CWD_UNSUPPORTED
                else -> return@report
            }
            synchronized(this) {
                if (start > record.latest) {
                    record.status = observed
                    record.latest = start
                }
            }
        }
    }
}

// Match the startup sequence, not arbitrary diagnostics from a user's command.
internal fun isStartupCwdFailure(stderr: String): Boolean =
    stderr.contains("shell-init: error retrieving current directory: getcwd:") &&
        stderr.lineSequence().any { raw ->
            val line = raw.trim()
            (line.startsWith("rikkahub: line 1: cd: /workspace: ") ||
                line.startsWith("rikkahub: line 1: cd: /workspace/")) &&
                line.endsWith(": Function not implemented")
        }
